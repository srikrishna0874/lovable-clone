package com.springboot.lovable_clone.service.impl;

import com.springboot.lovable_clone.dto.subscription.CheckoutRequest;
import com.springboot.lovable_clone.dto.subscription.CheckoutResponse;
import com.springboot.lovable_clone.dto.subscription.PortalResponse;
import com.springboot.lovable_clone.entity.Plan;
import com.springboot.lovable_clone.entity.User;
import com.springboot.lovable_clone.enums.SubscriptionStatus;
import com.springboot.lovable_clone.error.BadRequestException;
import com.springboot.lovable_clone.error.ResourceNotFoundException;
import com.springboot.lovable_clone.repository.PlanRepository;
import com.springboot.lovable_clone.repository.UserRepository;
import com.springboot.lovable_clone.security.AuthUtil;
import com.springboot.lovable_clone.service.PaymentProcessor;
import com.springboot.lovable_clone.service.SubscriptionService;
import com.stripe.StripeClient;
import com.stripe.exception.StripeException;
import com.stripe.model.*;
import com.stripe.model.checkout.Session;
import com.stripe.param.checkout.SessionCreateParams;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Map;

@Service
@RequiredArgsConstructor
@Slf4j
public class StripePaymentProcessor implements PaymentProcessor {

    private final AuthUtil authUtil;
    private final PlanRepository planRepository;
    private final StripeClient stripeClient;
    private final UserRepository userRepository;
    private final SubscriptionService subscriptionService;

    @Value("${client.url}")
    private String frontendUrl;

    @Override
    public CheckoutResponse createCheckoutSessionUrl(CheckoutRequest request) {

        Plan plan = planRepository.findById(request.planId())
                .orElseThrow(() -> new ResourceNotFoundException("Plan", request.planId().toString()));

        Long userId = authUtil.getCurrentUserId();
        User user = getUser(userId);

        var params = SessionCreateParams.builder()
                .addLineItem(
                        SessionCreateParams.LineItem.builder().setPrice(plan.getStripePriceId()).setQuantity(1L)
                                .build())
                .setMode(SessionCreateParams.Mode.SUBSCRIPTION)
                .setSubscriptionData(
                        new SessionCreateParams.SubscriptionData.Builder()
                                .setBillingMode(SessionCreateParams.SubscriptionData.BillingMode.builder()
                                        .setType(SessionCreateParams.SubscriptionData.BillingMode.Type.FLEXIBLE)
                                        .build())
                                .build()
                )
                .setSuccessUrl(frontendUrl + "/success.html?session_id={CHECKOUT_SESSION_ID}")
                .setCancelUrl(frontendUrl + "/cancel.html")
                .putMetadata("user_id", userId.toString())
                .putMetadata("plan_id", plan.getId().toString());

        try {

            String stripeCustomerId = user.getStripeCustomerId();
            if (stripeCustomerId == null || stripeCustomerId.isEmpty()) {
                params.setCustomerEmail(user.getUsername());
            } else {
                params.setCustomer(stripeCustomerId);
            }

            Session session =
                    stripeClient.v1().checkout().sessions()
                            .create(params.build()); // Making API call to Stripe backend.

            return new CheckoutResponse(session.getUrl());
        } catch (StripeException e) {
            throw new RuntimeException(e);
        }

    }

    @Override
    public PortalResponse openCustomerPortal() {
        Long userId = authUtil.getCurrentUserId();
        User user = getUser(userId);

        String stripeCustomerId = user.getStripeCustomerId();
        if (stripeCustomerId == null || stripeCustomerId.isEmpty()) {
            throw new BadRequestException("User does not have a stripe customer id, userId: {}" + userId);
        }

        try {
            var portalSession = com.stripe.model.billingportal.Session.create(
                    com.stripe.param.billingportal.SessionCreateParams.builder()
                            .setCustomer(stripeCustomerId)
                            .setReturnUrl(frontendUrl)
                            .build()
            );

            return new PortalResponse(portalSession.getUrl());
        } catch (StripeException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public void handleWebhookEvent(String type, StripeObject stripeObject, Map<String, String> metaData) {

        log.debug("Handling stripe event: {}", type);

        switch (type) {
            case "checkout.session.completed" ->
                    handleCheckoutSessionCompleted((Session) stripeObject, metaData);  // One time on checkout completed
            case "customer.subscription.updated" -> handleCustomerSubscriptionUpdated(
                    (Subscription) stripeObject);    // When user cancels / upgrades / any updates
            case "customer.subscription.deleted" -> handleCustomerSubscriptionDeleted(
                    (Subscription) stripeObject);    // When subscription ends, revoke the access
            case "invoice.paid" -> handleInvoicePaid((Invoice) stripeObject); // When invoice is paid
            case "invoice.payment_failed" ->
                    handleInvoicePaymentFailed((Invoice) stripeObject);  // When invoice is not paid, mark as PAST_DUE
            default -> log.debug("Ignoring the event: {}", type);
        }

    }

    private void handleCheckoutSessionCompleted(Session session, Map<String, String> metaData) {

        if (session == null) {
            log.error("Session object is null");
            return;
        }

        Long userId = Long.parseLong(metaData.get("user_id"));
        Long planId = Long.parseLong(metaData.get("plan_id"));

        String subscriptionId = session.getSubscription();
        String stripeCustomerId = session.getCustomer();

        User user = getUser(userId);
        if (user.getStripeCustomerId() == null) {
            user.setStripeCustomerId(stripeCustomerId);
            userRepository.save(user);
        }

        subscriptionService.activateSubscription(userId, planId, subscriptionId, stripeCustomerId);
    }

    private void handleCustomerSubscriptionUpdated(Subscription subscription) {

        if (subscription == null) {
            log.error("Subscription object is null inside handleCustomerSubscriptionUpdated");
            return;
        }

        SubscriptionStatus status = mapStripeStatusToEnum(subscription.getStatus());
        if (status == null) {
            log.warn("Subscription status '{}' for subscription: {}", subscription.getStatus(), subscription.getId());
            return;
        }

        SubscriptionItem item = subscription.getItems().getData().getFirst();
        Instant periodStart = toInstant(item.getCurrentPeriodStart());
        Instant periodEnd = toInstant(item.getCurrentPeriodEnd());

        Long planId = resolvePlanId(item.getPrice());

        subscriptionService.updateSubscription(subscription.getId(), status, periodStart, periodEnd, planId,
                subscription.getCancelAtPeriodEnd());

    }

    private void handleCustomerSubscriptionDeleted(Subscription subscription) {

        if (subscription == null) {
            log.error("Subscription object is null inside handleCustomerSubscriptionDeleted");
            return;
        }

        subscriptionService.cancelSubscription(subscription.getId());

    }

    private void handleInvoicePaid(Invoice invoice) {

        String subscriptionId = extractSubscriptionId(invoice);
        if (subscriptionId == null) return;

        try {
            Subscription subscription = Subscription.retrieve(subscriptionId); // SDK calling the stripe server.
            var item = subscription.getItems().getData().getFirst();

            Instant periodStart = toInstant(item.getCurrentPeriodStart());
            Instant periodEnd = toInstant(item.getCurrentPeriodEnd());

            log.info("Period start: {}", periodStart);
            log.info("Period end: {}", periodEnd);

            subscriptionService.renewSubscriptionPeriod(
                    subscriptionId,
                    periodStart,
                    periodEnd
            );

        } catch (StripeException e) {
            throw new RuntimeException(e);
        }
    }

    private void handleInvoicePaymentFailed(Invoice invoice) {

        String subscriptionId = extractSubscriptionId(invoice);
        if (subscriptionId == null) return;

        subscriptionService.markSubscriptionPastDue(subscriptionId);
    }


    private User getUser(Long userId) {
        return userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User", userId.toString()));
    }

    private SubscriptionStatus mapStripeStatusToEnum(String status) {

        return switch (status) {
            case "active" -> SubscriptionStatus.ACTIVE;
            case "trailing" -> SubscriptionStatus.TRAILING;
            case "past_due", "unpaid", "paused", "incomplete_expired" -> SubscriptionStatus.PAST_DUE;
            case "cancelled" -> SubscriptionStatus.CANCELLED;
            case "incomplete" -> SubscriptionStatus.INCOMPLETE;
            default -> {
                log.warn("Unmapped Stripe status: {}", status);
                yield null;
            }
        };
    }


    private Instant toInstant(Long epoch) {

        return epoch != null ? Instant.ofEpochSecond(epoch) : null;
    }


    private Long resolvePlanId(Price price) {

        if (price == null || price.getId() == null) {
            return null;
        }

        return planRepository.findByStripePriceId(price.getId())
                .map(Plan::getId)
                .orElse(null);
    }

    private String extractSubscriptionId(Invoice invoice) {

        var parent = invoice.getParent();
        if (parent == null) {
            return null;
        }

        var subDetails = parent.getSubscriptionDetails();
        if (subDetails == null) {
            return null;
        }

        return subDetails.getSubscription();

    }

}

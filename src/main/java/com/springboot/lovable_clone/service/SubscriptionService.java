package com.springboot.lovable_clone.service;

import com.springboot.lovable_clone.dto.subscription.CheckoutRequest;
import com.springboot.lovable_clone.dto.subscription.CheckoutResponse;
import com.springboot.lovable_clone.dto.subscription.PortalResponse;
import com.springboot.lovable_clone.dto.subscription.SubscriptionResponse;
import com.springboot.lovable_clone.enums.SubscriptionStatus;

import java.time.Instant;

public interface SubscriptionService {

    SubscriptionResponse getCurrentSubscription();

    void activateSubscription(Long userId, Long planId, String subscriptionId, String stripeCustomerId);

    void updateSubscription(String gatewaySubscriptionId, SubscriptionStatus status, Instant periodStart, Instant periodEnd, Long planId, Boolean cancelAtPeriodEnd);

    void cancelSubscription(String gatewaySubscriptionId);

    void renewSubscriptionPeriod(String subscriptionId, Instant periodStart, Instant periodEnd);

    void markSubscriptionPastDue(String subscriptionId);

    boolean canCreateNewProject();
}

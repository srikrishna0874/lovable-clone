package com.springboot.lovable_clone.dto.chat;

public record ChatRequest(
        String message,
        Long projectId
) {
}

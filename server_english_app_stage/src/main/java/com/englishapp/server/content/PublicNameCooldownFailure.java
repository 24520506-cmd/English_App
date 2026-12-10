package com.englishapp.server.content;

import java.time.Instant;

public class PublicNameCooldownFailure extends RuntimeException {
    private final Instant nextChangeAt;
    public PublicNameCooldownFailure(Instant nextChangeAt) {
        super("Bạn chỉ có thể đổi tên công khai một lần trong mỗi 30 ngày.");
        this.nextChangeAt = nextChangeAt;
    }
    public Instant nextChangeAt() { return nextChangeAt; }
}

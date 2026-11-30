package com.react.auth.event;

import java.util.List;

public record AccountWithdrawn(long userId, List<Long> roomIds) {
    public AccountWithdrawn {
        roomIds = List.copyOf(roomIds);
    }
}

package com.widyu.followup.dto.response;

import com.widyu.followup.FollowupCard;

public record CurrentFollowupResponse(FollowupCardResponse card, long serverTimeMs) {
    public static CurrentFollowupResponse of(FollowupCard card, boolean closeAllowed, long serverTimeMs) {
        FollowupCardResponse response = null;
        if (card != null) {
            response = FollowupCardResponse.of(card, closeAllowed);
        }
        return new CurrentFollowupResponse(response, serverTimeMs);
    }
}

package eai.dto;

import com.google.gson.annotations.SerializedName;

/** status는 자동 처리에, message는 사용자 안내에 쓴다. */
public record ApiResponse(
        String status,
        String message,
        String receipt,
        @SerializedName("batch") OrderResult orderResult,
        String reportAction) {}

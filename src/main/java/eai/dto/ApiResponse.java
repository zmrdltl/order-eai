package eai.dto;

import com.google.gson.annotations.SerializedName;

/** 기존 클라이언트는 주문 접수 결과를 JSON의 batch 필드에서 읽는다. */
public record ApiResponse(
        String status,
        String receipt,
        @SerializedName("batch") OrderResult orderResult) {}

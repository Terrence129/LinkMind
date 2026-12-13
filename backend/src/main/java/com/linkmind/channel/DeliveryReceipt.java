package com.linkmind.channel;

/** Adapters validate native identifiers before handing a receipt to the shared outbox. */
public record DeliveryReceipt(String state, String sendId, String serverId, String evidence) {
    public static final DeliveryReceipt UNKNOWN = new DeliveryReceipt("UNKNOWN",null,null,null);
}

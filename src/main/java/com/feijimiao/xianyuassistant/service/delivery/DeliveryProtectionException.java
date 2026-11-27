package com.feijimiao.xianyuassistant.service.delivery;

import com.feijimiao.xianyuassistant.exception.BusinessException;

/** A verified rule hit, distinct from a platform lookup failure. */
public class DeliveryProtectionException extends BusinessException {
    public enum Rule { BLACKLIST, LOW_CREDIT, REPEAT_ACCOUNT, REPEAT_GLOBAL, UNCONFIRMED }
    private final Rule rule;
    private final String buyerId;
    private final String buyerMessage;

    public DeliveryProtectionException(Rule rule, String buyerId, String buyerMessage, String reason) {
        super(reason);
        this.rule = rule;
        this.buyerId = buyerId;
        this.buyerMessage = buyerMessage;
    }
    public Rule rule() { return rule; }
    public String buyerId() { return buyerId; }
    public String buyerMessage() { return buyerMessage; }
}

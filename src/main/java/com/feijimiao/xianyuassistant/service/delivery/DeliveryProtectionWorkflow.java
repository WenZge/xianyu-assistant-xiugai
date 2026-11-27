package com.feijimiao.xianyuassistant.service.delivery;

import com.feijimiao.xianyuassistant.entity.XianyuAutomationConfig;
import com.feijimiao.xianyuassistant.entity.XianyuGoodsOrder;
import com.feijimiao.xianyuassistant.mapper.XianyuGoodsConfigMapper;
import com.feijimiao.xianyuassistant.mapper.XianyuGoodsOrderMapper;
import com.feijimiao.xianyuassistant.service.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import java.util.*;
import static com.feijimiao.xianyuassistant.service.BuyerInteractionApi.*;

/** Persists rule hits after the inventory transaction has rolled back. */
@Slf4j
@Service
public class DeliveryProtectionWorkflow {
    private final JdbcTemplate db;
    private final AutomationSettingsService settings;
    private final DeliveryProtectionService protection;
    private final XianyuGoodsOrderMapper orders;
    private final XianyuGoodsConfigMapper goods;
    private final BuyerInteractionApi seller;
    private final WebSocketService websocket;
    private final SentMessageSaveService messages;
    private final AutoDeliveryService delivery;
    private final OrderDeliveryLock locks;

    public DeliveryProtectionWorkflow(JdbcTemplate db, AutomationSettingsService settings, DeliveryProtectionService protection,
            XianyuGoodsOrderMapper orders, XianyuGoodsConfigMapper goods, BuyerInteractionApi seller,
            @Lazy WebSocketService websocket, SentMessageSaveService messages, @Lazy AutoDeliveryService delivery, OrderDeliveryLock locks) {
        this.db=db; this.settings=settings; this.protection=protection; this.orders=orders; this.goods=goods;
        this.seller=seller; this.websocket=websocket; this.messages=messages; this.delivery=delivery; this.locks=locks;
    }

    public void onFailure(Long accountId, String goodsId, String orderId, String sid, Exception failure) {
        if (!(failure instanceof DeliveryProtectionException hit)) return;
        synchronized (locks.forOrder(accountId, orderId)) {
            try {
                var order = orders.selectByAccountIdAndOrderId(accountId, orderId);
                if (order == null) {
                    order = new XianyuGoodsOrder();
                    order.setXianyuAccountId(accountId); order.setXyGoodsId(goodsId); order.setOrderId(orderId);
                    order.setPnmId("protection_" + orderId); order.setState(-1); order.setConfirmState(0);
                    order.setBuyerUserId(hit.buyerId()); order.setSid(sid); order.setFailReason(hit.getMessage());
                    orders.insert(order);
                } else {
                    if (Integer.valueOf(1).equals(order.getState())) return;
                    if (sid == null || sid.isBlank()) sid = order.getSid();
                    orders.updateBuyerSession(order.getId(), sid, hit.buyerId(), order.getBuyerUserName());
                    orders.updateStateContentAndFailReason(order.getId(), -1, order.getContent(), hit.getMessage());
                }
                String message = Objects.toString(hit.buyerMessage(), "").trim();
                db.update("INSERT INTO xianyu_delivery_protection_record(xianyu_account_id,order_id,goods_id,buyer_id,sid,rule,message,waiting,next_check_at) VALUES(?,?,?,?,?,?,?,?,?) "
                        + "ON CONFLICT(xianyu_account_id,order_id,rule) DO UPDATE SET sid=excluded.sid,message=excluded.message,waiting=excluded.waiting",
                        accountId, orderId, goodsId, hit.buyerId(), sid, hit.rule().name(), message,
                        hit.rule() == DeliveryProtectionException.Rule.UNCONFIRMED ? 1 : 0, System.currentTimeMillis()+60000);
                notifyBuyer(accountId, orderId, goodsId, sid, hit.buyerId(), hit.rule(), message);
            } catch (Exception e) {
                log.warn("【账号{}】保存发货保护或发送通知失败: orderId={}", accountId, orderId, e);
            }
        }
    }

    private void notifyBuyer(Long accountId, String orderId, String goodsId, String sid, String buyerId,
                             DeliveryProtectionException.Rule rule, String message) {
        if (message.isBlank() || sid == null || sid.isBlank() || !websocket.isConnected(accountId)) return;
        // Claim before sending: a timeout/restart must not repeatedly send the same notification.
        int claimed = db.update("UPDATE xianyu_delivery_protection_record SET notified=2 WHERE xianyu_account_id=? AND order_id=? AND rule=? AND notified=0",
                accountId, orderId, rule.name());
        if (claimed != 1) return;
        String cid = sid.replace("@goofish", "");
        boolean sent = websocket.sendMessageWithResult(accountId, cid, buyerId.replace("@goofish", ""), message);
        db.update("UPDATE xianyu_delivery_protection_record SET notified=? WHERE xianyu_account_id=? AND order_id=? AND rule=?",
                sent ? 1 : -1, accountId, orderId, rule.name());
        if (sent) messages.saveAiAssistantReply(accountId, cid, buyerId, message, goodsId);
        else log.warn("【账号{}】保护通知未获发送确认，请核实聊天记录: orderId={}, rule={}", accountId, orderId, rule);
    }

    @Scheduled(fixedDelay = 60000, initialDelay = 60000)
    public void checkWaitingOrders() {
        var due = db.queryForList("SELECT * FROM xianyu_delivery_protection_record WHERE next_check_at<=? AND (waiting=1 OR (notified=0 AND message<>'')) ORDER BY next_check_at,id LIMIT 100", System.currentTimeMillis());
        for (var row : due) {
            Long accountId = ((Number) row.get("xianyu_account_id")).longValue();
            String orderId = text(row.get("order_id"));
            synchronized (locks.forOrder(accountId, orderId)) {
                db.update("UPDATE xianyu_delivery_protection_record SET next_check_at=? WHERE id=?", System.currentTimeMillis()+60000, row.get("id"));
                try { checkWaitingOrder(accountId, orderId, row); }
                catch (Exception e) { log.debug("【账号{}】发货保护等待复查: orderId={}, reason={}", accountId, orderId, e.getMessage()); }
            }
        }
    }

    private void checkWaitingOrder(Long accountId, String orderId, Map<String,Object> row) {
        var order = orders.selectByAccountIdAndOrderId(accountId, orderId);
        if (order == null || Integer.valueOf(1).equals(order.getState())) { finish(accountId, orderId); return; }
        var config = settings.get(accountId);
        var rule = DeliveryProtectionException.Rule.valueOf(text(row.get("rule")));
        String message = enabledMessage(config, rule);
        boolean notify = ((Number)row.get("notified")).intValue() == 0 && !message.isBlank();
        if (!notify) db.update("UPDATE xianyu_delivery_protection_record SET notified=CASE WHEN notified=0 THEN 3 ELSE notified END WHERE id=?", row.get("id"));
        var goodsConfig = goods.selectByAccountAndGoodsId(accountId, order.getXyGoodsId());
        boolean resume = ((Number)row.get("waiting")).intValue() == 1 && config.isBlockUnconfirmed()
                && config.isAutoDeliverWhenUnconfirmedCleared() && goodsConfig != null && Integer.valueOf(1).equals(goodsConfig.getXianyuAutoDeliveryOn());
        if (!resume && !notify) return;
        var detail = seller.call(accountId, "mtop.taobao.idle.trade.merchant.full.info", Map.of("tid", orderId));
        var common = map(map(detail.get("module")).get("merchantCommonData"));
        String state = text(common.get("orderStatus"));
        if (state.contains("关闭") || state.contains("取消") || state.contains("交易成功") || state.contains("已完成")
                || (state.contains("待收货") || state.contains("待确认收货")) || state.contains("已发货") || state.contains("等待买家确认收货")
                || Set.of("TRADE_CLOSED","TRADE_SUCCESS","WAIT_BUYER_CONFIRM_GOODS").contains(state)) {
            finish(accountId, orderId); return;
        }
        if (Boolean.parseBoolean(text(common.get("inRefund"))) || text(common.get("refundStatusDesc")).contains("退款")
                || !(Set.of("待发货","等待卖家发货","WAIT_SELLER_SEND_GOODS").contains(state))) return;
        try {
            if (resume) protection.checkForResume(accountId, order.getXyGoodsId(), orderId, order.getBuyerUserId());
            else protection.check(accountId, order.getXyGoodsId(), orderId, order.getBuyerUserId());
        } catch (DeliveryProtectionException hit) {
            onFailure(accountId, order.getXyGoodsId(), orderId, order.getSid(), hit);
            return;
        }
        // The old warning is obsolete once the protections pass.
        db.update("UPDATE xianyu_delivery_protection_record SET notified=3 WHERE xianyu_account_id=? AND order_id=? AND notified=0", accountId, orderId);
        if (resume) {
            delivery.executeDelivery(order.getId(), accountId, order.getXyGoodsId(), order.getSid(), orderId, order.getBuyerUserName(), false);
            var saved = orders.selectByAccountIdAndOrderId(accountId, orderId);
            if (saved != null && Integer.valueOf(1).equals(saved.getState())) finish(accountId, orderId);
        }
    }

    private String enabledMessage(XianyuAutomationConfig c, DeliveryProtectionException.Rule rule) {
        return Objects.toString(switch (rule) {
            case BLACKLIST -> c.isBlacklistEnabled() ? c.getBlacklistMessage() : "";
            case LOW_CREDIT -> c.isBlockLowCredit() ? c.getLowCreditMessage() : "";
            case REPEAT_ACCOUNT -> c.isBlockRepeatAccount() ? c.getRepeatAccountMessage() : "";
            case REPEAT_GLOBAL -> c.isBlockRepeatGlobal() ? c.getRepeatGlobalMessage() : "";
            case UNCONFIRMED -> c.isBlockUnconfirmed() ? c.getUnconfirmedMessage() : "";
        }, "").trim();
    }

    private void finish(Long accountId, String orderId) {
        db.update("UPDATE xianyu_delivery_protection_record SET waiting=0,notified=CASE WHEN notified=0 THEN 3 ELSE notified END WHERE xianyu_account_id=? AND order_id=?", accountId, orderId);
    }
}

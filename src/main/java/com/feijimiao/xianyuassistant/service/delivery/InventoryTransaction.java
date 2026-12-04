package com.feijimiao.xianyuassistant.service.delivery;

import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.sql.SQLException;
import java.util.function.Supplier;

/** Serialize local reservations through commit; retry only a rolled-back SQLite busy attempt. */
@Component
public class InventoryTransaction {
    private final TransactionTemplate transaction;

    public InventoryTransaction(PlatformTransactionManager manager) {
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public synchronized <T> T execute(Supplier<T> reservation) {
        for (int attempt = 0; ; attempt++) {
            RuntimeException[] callbackFailure = new RuntimeException[1];
            try {
                return transaction.execute(status -> {
                    try { return reservation.get(); }
                    catch (RuntimeException e) { callbackFailure[0] = e; throw e; }
                });
            } catch (RuntimeException e) {
                // A commit/rollback failure has an uncertain outcome and must not be replayed.
                if (e != callbackFailure[0] || !isBusy(e) || attempt >= 3) throw e;
                try { Thread.sleep(100L * (attempt + 1)); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("库存预留重试被中断", interrupted);
                }
            }
        }
    }

    private static boolean isBusy(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && (sql.getErrorCode() & 0xff) == 5) return true;
        }
        return false;
    }
}

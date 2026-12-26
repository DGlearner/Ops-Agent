package io.github.dglearner.shop.order.order;

import io.github.dglearner.shop.order.task.InventoryAction;
import io.github.dglearner.shop.order.task.InventoryTaskRepository;
import io.github.dglearner.shop.order.task.InventoryTasks;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Final status changes, shared by order placement and background recovery. */
@Component
public class OrderSettlement {

    private final OrderRepository orders;
    private final InventoryTaskRepository taskRepository;
    private final InventoryTasks tasks;
    private final TransactionTemplate tx;
    private final ApplicationEventPublisher events;

    public OrderSettlement(OrderRepository orders, InventoryTaskRepository taskRepository, InventoryTasks tasks,
            TransactionTemplate tx, ApplicationEventPublisher events) {
        this.orders = orders;
        this.taskRepository = taskRepository;
        this.tasks = tasks;
        this.tx = tx;
        this.events = events;
    }

    /** Commit a terminal receipt and the unit-return outbox together. A concurrent placement wins if it
     * inserted the order first; its own recovery path is then responsible for any remaining steps. */
    boolean cancelUnplaced(String orderId, String saleId, String userId, String currency, FailureReason reason) {
        try {
            tx.executeWithoutResult(status -> {
                orders.insertCancelledFlashSale(orderId, saleId, userId, currency, reason);
                events.publishEvent(new OrderCancelled(orderId));
            });
            return true;
        } catch (DuplicateKeyException e) {
            if (orders.find(orderId).filter(o -> saleId.equals(o.flashSaleId()) && userId.equals(o.userId()))
                    .isEmpty()) {
                throw e;
            }
            return false;
        }
    }

    /**
     * Moves the order to its final status and records the inventory command in the same transaction, then sends the
     * command. If sending fails the command stays pending and is retried, so stock is never left reserved. Does
     * nothing if the order is no longer in {@code from}. Returns the order as it now is.
     */
    public Order settle(String orderId, OrderStatus from, OrderStatus to, FailureReason reason,
            InventoryAction action) {
        boolean moved = Boolean.TRUE.equals(tx.execute(status -> {
            if (!orders.transition(orderId, from, to, reason)) {
                return false;
            }
            taskRepository.insert(orderId, action);
            if (to == OrderStatus.CANCELLED) {
                events.publishEvent(new OrderCancelled(orderId));
            }
            return true;
        }));
        if (moved) {
            tasks.execute(orderId, action);
        }
        return orders.find(orderId).orElseThrow();
    }

    /** Cancels an order that holds no stock, e.g. because inventory had none. Does nothing if it left {@code from}. */
    public Order cancel(String orderId, OrderStatus from, FailureReason reason) {
        tx.executeWithoutResult(status -> {
            if (orders.transition(orderId, from, OrderStatus.CANCELLED, reason)) {
                events.publishEvent(new OrderCancelled(orderId));
            }
        });
        return orders.find(orderId).orElseThrow();
    }
}

-- Cancellation returns the unit in Redis. Preserve the old order as a receipt, but let the buyer
-- place another order. MySQL permits multiple NULLs in a unique key, including for regular orders.
ALTER TABLE orders
    DROP INDEX orders_flash_sale_buyer,
    ADD UNIQUE INDEX orders_flash_sale_active_buyer
        (flash_sale_id, user_id, (IF(status = 'CANCELLED', NULL, 1)));

-- MySQL 8, isolated shop only. Set @sale_id, @buyers, @first_ms and @last_ms in the same session (see README.md).
-- Orders store UTC DATETIME(3); the first 48 bits of an order's UUIDv7 encode the allocation time in ms.
SET time_zone = '+00:00';

WITH confirmed AS (
    SELECT o.user_id,
           CAST(CONV(CONCAT(LEFT(o.order_id, 8), SUBSTR(o.order_id, 10, 4)), 16, 10) AS SIGNED) AS issued_ms,
           UNIX_TIMESTAMP(t.updated_at) * 1000 AS done_ms
    FROM shop_order.orders o
    JOIN shop_payment.payment p USING (order_id)
    JOIN shop_inventory.reservation r USING (order_id)
    JOIN shop_order.inventory_task t USING (order_id)
    WHERE o.flash_sale_id = @sale_id AND o.status = 'PAID'
      AND p.status = 'SUCCEEDED' AND p.user_id = o.user_id
      AND p.currency = o.currency AND p.amount_cents = o.amount_cents
      AND r.status = 'CONFIRMED' AND t.action = 'CONFIRM' AND t.status = 'DONE'
), ranked AS (
    SELECT *, done_ms - issued_ms AS latency_ms,
           ROW_NUMBER() OVER (ORDER BY done_ms - issued_ms) AS pos,
           COUNT(*) OVER () AS n
    FROM confirmed
)
SELECT @sale_id AS sale_id, COUNT(*) AS completed, COUNT(DISTINCT user_id) AS buyers_paid,
       ROUND(100 * COUNT(DISTINCT user_id) / NULLIF(@buyers, 0), 3) AS paid_pct,
       MAX(CASE WHEN pos = CEIL(0.95 * n) THEN latency_ms END) AS p95_ms,
       MAX(CASE WHEN pos = CEIL(0.99 * n) THEN latency_ms END) AS p99_ms,
       GREATEST(0, MAX(done_ms) - @last_ms) AS drain_ms,
       CASE WHEN MAX(done_ms) > @first_ms
            THEN ROUND(1000 * COUNT(*) / (MAX(done_ms) - @first_ms), 3) END AS completed_tps
FROM ranked;

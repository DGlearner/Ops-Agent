package io.github.dglearner.shop.order.flashsale;

import io.github.dglearner.shop.common.ApiException;
import io.github.dglearner.shop.common.Ids;
import io.github.dglearner.shop.common.LogEvents;
import io.github.dglearner.shop.order.order.OrderService;
import io.github.dglearner.shop.order.redis.RedisFailureLog;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * The flash sale's front door (docs/shop-design.md §16.2). Redis admits buyers without locking the stock row.
 * Cache misses and replays can read MySQL. Consumers place accepted orders asynchronously.
 */
@Service
public class FlashSaleService {

    private static final Logger log = LoggerFactory.getLogger(FlashSaleService.class);
    private static final Pattern SALE_ID =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    /** How a purchase went: queued now, an earlier order of the same buyer, or sold out. */
    public sealed interface Purchase {

        record Accepted(FlashSaleOrderView order) implements Purchase {
        }

        record Repeated(FlashSaleOrderView order) implements Purchase {
        }

        record SoldOut() implements Purchase {
        }
    }

    private final FlashSaleRepository sales;
    private final FlashSaleStore store;
    private final OrderService orders;
    private final RedisFailureLog redisFailures;
    private final MeterRegistry registry;
    private final Set<String> soldOutLogged = ConcurrentHashMap.newKeySet();

    public FlashSaleService(FlashSaleRepository sales, FlashSaleStore store, OrderService orders,
            RedisFailureLog redisFailures, MeterRegistry registry) {
        this.sales = sales;
        this.store = store;
        this.orders = orders;
        this.redisFailures = redisFailures;
        this.registry = registry;
    }

    /** Opens a sale now, for {@code open}: saved in MySQL, then loaded into Redis. */
    public FlashSale create(String sku, int stock, Duration open) {
        Instant now = Instant.now();
        FlashSale sale = new FlashSale(Ids.newId(), sku, stock, now, now.plus(open));
        sales.insert(sale);
        store.load(sale);
        log.atInfo().addKeyValue(LogEvents.ACTION, "flash_sale_created").addKeyValue("flash_sale_id", sale.saleId())
                .addKeyValue("sku", sku).addKeyValue("stock", stock).addKeyValue("ends_at", sale.endsAt())
                .log("Flash sale created");
        return sale;
    }

    public Purchase buy(String saleId, String userId, String paymentToken) {
        openSale(saleId);
        FlashSaleStore.Attempt attempt;
        try {
            attempt = store.tryBuy(saleId, userId, Ids.newId(), paymentToken);
        } catch (DataAccessException e) {
            count("unavailable");
            redisFailures.failed("try_buy", e);
            throw unavailable(saleId);
        }
        return switch (attempt.outcome()) {
            case ACCEPTED -> {
                count("accepted");
                yield new Purchase.Accepted(FlashSaleOrderView.queued(attempt.orderId(), saleId, userId));
            }
            case BOUGHT -> {
                count("repeated");
                yield new Purchase.Repeated(order(saleId, attempt.orderId()));
            }
            case SOLD_OUT -> {
                count("sold_out");
                if (soldOutLogged.add(saleId)) {
                    log.atInfo().addKeyValue(LogEvents.ACTION, "flash_sale_sold_out")
                            .addKeyValue("flash_sale_id", saleId).log("Flash sale sold out");
                }
                yield new Purchase.SoldOut();
            }
            case BUSY -> {
                count("busy");
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "FLASH_SALE_BUSY",
                        "The order queue is full. Retry shortly").with("sale_id", saleId);
            }
            case UNAVAILABLE -> {
                count("unavailable");
                throw unavailable(saleId);
            }
            case NO_SALE -> {
                count("not_loaded");
                log.atError().addKeyValue(LogEvents.ACTION, "flash_sale_not_loaded")
                        .addKeyValue("flash_sale_id", saleId).log("Open flash sale is missing from Redis");
                throw unavailable(saleId);
            }
        };
    }

    /** The order as its buyer sees it: QUEUED until the queue reaches it, then the order itself. */
    public FlashSaleOrderView order(String saleId, String orderId) {
        return placed(saleId, orderId).or(() -> queued(saleId, orderId))
                // A cancellation can commit and remove the Redis mapping between the first two reads.
                .or(() -> placed(saleId, orderId))
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND",
                        "No order " + orderId + " in flash sale " + saleId).with("order_id", orderId));
    }

    private Optional<FlashSaleOrderView> placed(String saleId, String orderId) {
        return orders.find(orderId).filter(o -> saleId.equals(o.flashSaleId())).map(FlashSaleOrderView::of);
    }

    private Optional<FlashSaleOrderView> queued(String saleId, String orderId) {
        try {
            return store.buyerOf(saleId, orderId).map(buyer -> FlashSaleOrderView.queued(orderId, saleId, buyer));
        } catch (DataAccessException e) {
            redisFailures.failed("find_order", e);
            throw unavailable(saleId);
        }
    }

    /** The sale and how many units it still has to give out. */
    public Map<String, Object> status(String saleId) {
        FlashSale sale = sale(saleId);
        try {
            return Map.of("sale", sale, "units_left", store.unitsLeft(saleId));
        } catch (DataAccessException e) {
            redisFailures.failed("units_left", e);
            throw unavailable(saleId);
        }
    }

    private void openSale(String saleId) {
        FlashSale sale = sale(saleId);
        Instant now = Instant.now();
        if (now.isBefore(sale.startsAt())) {
            throw new ApiException(HttpStatus.CONFLICT, "FLASH_SALE_NOT_STARTED", "The flash sale has not started")
                    .with("sale_id", saleId).with("starts_at", sale.startsAt());
        }
        if (!sale.openAt(now)) {
            throw new ApiException(HttpStatus.CONFLICT, "FLASH_SALE_ENDED", "The flash sale has ended")
                    .with("sale_id", saleId).with("ends_at", sale.endsAt());
        }
    }

    private FlashSale sale(String saleId) {
        if (!SALE_ID.matcher(saleId).matches()) {
            throw notFound(saleId);
        }
        return sales.cached(saleId).orElseThrow(() -> notFound(saleId));
    }

    private void count(String result) {
        registry.counter("shop.flash_sale.requests", "result", result).increment();
    }

    private static ApiException notFound(String saleId) {
        return new ApiException(HttpStatus.NOT_FOUND, "FLASH_SALE_NOT_FOUND", "No flash sale " + saleId)
                .with("sale_id", saleId);
    }

    private static ApiException unavailable(String saleId) {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "FLASH_SALE_UNAVAILABLE",
                "The flash sale cannot take orders right now; try again shortly").with("sale_id", saleId);
    }
}

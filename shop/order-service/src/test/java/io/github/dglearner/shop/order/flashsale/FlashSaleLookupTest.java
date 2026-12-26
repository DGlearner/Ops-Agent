package io.github.dglearner.shop.order.flashsale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.dglearner.shop.order.order.FailureReason;
import io.github.dglearner.shop.order.order.Order;
import io.github.dglearner.shop.order.order.OrderService;
import io.github.dglearner.shop.order.order.OrderStatus;
import io.github.dglearner.shop.order.redis.RedisFailureLog;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class FlashSaleLookupTest {

    @Test
    void cancellationBetweenTheDatabaseAndRedisReadsDoesNotLookLikeAnUnknownOrder() {
        var orders = mock(OrderService.class);
        var store = mock(FlashSaleStore.class);
        var service = new FlashSaleService(mock(FlashSaleRepository.class), store, orders, new RedisFailureLog(),
                new SimpleMeterRegistry());
        var cancelled = new Order("id", "buyer", OrderStatus.CANCELLED, FailureReason.QUEUE_EXHAUSTED,
                0, "CNY", List.of(), Instant.EPOCH, Instant.EPOCH, "sale");
        when(orders.find("id")).thenReturn(Optional.empty()).thenReturn(Optional.of(cancelled));
        when(store.buyerOf("sale", "id")).thenReturn(Optional.empty());

        assertThat(service.order("sale", "id")).isEqualTo(FlashSaleOrderView.of(cancelled));
    }
}

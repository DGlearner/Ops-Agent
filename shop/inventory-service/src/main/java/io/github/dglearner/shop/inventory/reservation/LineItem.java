package io.github.dglearner.shop.inventory.reservation;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Comparator;
import java.util.List;

public record LineItem(@NotBlank @Size(max = 32) String sku, @Min(1) @Max(100) int quantity) {

    /** Requests and persisted items must agree on lock order even under a case-insensitive MySQL collation. */
    static List<LineItem> inLockOrder(List<LineItem> items) {
        return items.size() <= 1 ? List.copyOf(items)
                : items.stream().sorted(Comparator.comparing(LineItem::sku)).toList();
    }
}

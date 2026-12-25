package org.pragmatica.aether.example.pricing.analytics;

import java.util.List;

import org.pragmatica.aether.example.pricing.catalog.CatalogSlice.HighValueOrderEvent;
import org.pragmatica.aether.resource.db.RowMapper;
import org.pragmatica.aether.resource.db.Sql;
import org.pragmatica.aether.resource.db.SqlConnector;
import org.pragmatica.aether.slice.annotation.Slice;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;


@Slice
public interface AnalyticsSlice {
    record EmptyRequest() {}

    record HourlyBucket(int hour, int orderCount, long revenueCents) {
        static HourlyBucket hourlyBucket(int hour, int orderCount, long revenueCents) {
            return new HourlyBucket(hour, orderCount, revenueCents);
        }
    }

    record HighValueSummary(int totalOrders, long totalRevenueCents, List<HourlyBucket> hourlyDistribution) {
        public HighValueSummary {
            hourlyDistribution = List.copyOf(hourlyDistribution);
        }

        static HighValueSummary highValueSummary(int totalOrders,
                                                 long totalRevenueCents,
                                                 List<HourlyBucket> hourlyDistribution) {
            return new HighValueSummary(totalOrders, totalRevenueCents, hourlyDistribution);
        }
    }

    @HighValueOrderSubscription
    Promise<Unit> onHighValueOrder(HighValueOrderEvent event);

    Promise<HighValueSummary> getHighValueSummary(EmptyRequest request);

    @FunctionalInterface
    interface InsertOrder {
        Promise<Unit> insert(HighValueOrderEvent event);

        static InsertOrder insertOrder(@Sql SqlConnector db) {
            return event -> db.update("INSERT INTO high_value_orders (product_id, quantity, total_cents, region_code) VALUES (?, ?, ?, ?)",
                                      event.productId(),
                                      event.quantity(),
                                      event.totalCents(),
                                      event.regionCode())
                              .mapToUnit();
        }
    }

    @FunctionalInterface
    interface LoadHourlyBuckets {
        Promise<List<HourlyBucket>> today();

        static LoadHourlyBuckets loadHourlyBuckets(@Sql SqlConnector db) {
            var selectHourly = "SELECT EXTRACT(HOUR FROM created_at) AS hr, COUNT(*) AS order_count, SUM(total_cents) AS revenue"
                             + " FROM high_value_orders WHERE created_at >= CURRENT_DATE"
                             + " GROUP BY EXTRACT(HOUR FROM created_at) ORDER BY hr";

            return () -> db.queryList(selectHourly, LoadHourlyBuckets::mapBucket);
        }

        private static Result<HourlyBucket> mapBucket(RowMapper.RowAccessor row) {
            return Result.all(row.getInt("hr"),
                              row.getInt("order_count"),
                              row.getLong("revenue"))
                         .map(HourlyBucket::new);
        }
    }

    static AnalyticsSlice analyticsSlice(InsertOrder insertOrder, LoadHourlyBuckets loadHourlyBuckets) {
        record analyticsSlice(InsertOrder insertOrder, LoadHourlyBuckets loadHourlyBuckets) implements AnalyticsSlice {
            @Override
            public Promise<Unit> onHighValueOrder(HighValueOrderEvent event) {
                return insertOrder.insert(event);
            }

            @Override
            public Promise<HighValueSummary> getHighValueSummary(EmptyRequest request) {
                return loadHourlyBuckets.today()
                                        .map(analyticsSlice::toSummary);
            }

            private static HighValueSummary toSummary(List<HourlyBucket> buckets) {
                var totalOrders = buckets.stream().mapToInt(HourlyBucket::orderCount).sum();
                var totalRevenue = buckets.stream().mapToLong(HourlyBucket::revenueCents).sum();

                return new HighValueSummary(totalOrders, totalRevenue, buckets);
            }
        }

        return new analyticsSlice(insertOrder, loadHourlyBuckets);
    }
}

package org.pragmatica.aether.example.pricing.discount;

import org.pragmatica.aether.resource.db.Sql;
import org.pragmatica.aether.resource.db.SqlConnector;
import org.pragmatica.aether.slice.annotation.Slice;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;


@Slice
public interface DiscountSlice {
    record DiscountRequest(String couponCode, int subtotalCents) {
        static DiscountRequest discountRequest(String couponCode, int subtotalCents) {
            return new DiscountRequest(couponCode, subtotalCents);
        }
    }

    record DiscountResponse(int discountAmountCents, String appliedCode) {
        static DiscountResponse discountResponse(int discountAmountCents, String appliedCode) {
            return new DiscountResponse(discountAmountCents, appliedCode);
        }
    }

    Promise<DiscountResponse> calculateDiscount(DiscountRequest request);

    @FunctionalInterface
    interface LoadPercentOff {
        Promise<Option<Integer>> percentOff(String couponCode);

        static LoadPercentOff loadPercentOff(@Sql SqlConnector db) {
            return couponCode -> db.queryOptional("SELECT percent_off FROM discount_codes WHERE code = ?",
                                                  row -> row.getInt("percent_off"),
                                                  couponCode);
        }
    }

    static DiscountSlice discountSlice(LoadPercentOff loadPercentOff) {
        record discountSlice(LoadPercentOff loadPercentOff) implements DiscountSlice {
            @Override
            public Promise<DiscountResponse> calculateDiscount(DiscountRequest request) {
                var couponCode = request.couponCode();

                return loadPercentOff.percentOff(couponCode)
                                     .map(maybePercent -> resolveDiscount(request, maybePercent));
            }

            private static DiscountResponse resolveDiscount(DiscountRequest request, Option<Integer> maybePercent) {
                return maybePercent.map(pct -> discountFor(request, pct))
                                   .or(noDiscount());
            }

            private static DiscountResponse discountFor(DiscountRequest request, int percentOff) {
                return new DiscountResponse(request.subtotalCents() * percentOff / 100, request.couponCode());
            }

            private static DiscountResponse noDiscount() {
                return new DiscountResponse(0, "");
            }
        }

        return new discountSlice(loadPercentOff);
    }
}

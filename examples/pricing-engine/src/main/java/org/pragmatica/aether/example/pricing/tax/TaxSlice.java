package org.pragmatica.aether.example.pricing.tax;

import org.pragmatica.aether.resource.db.Sql;
import org.pragmatica.aether.resource.db.SqlConnector;
import org.pragmatica.aether.slice.annotation.Slice;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;


@Slice
public interface TaxSlice {
    record TaxRequest(String regionCode, int amountCents) {
        static TaxRequest taxRequest(String regionCode, int amountCents) {
            return new TaxRequest(regionCode, amountCents);
        }
    }

    record TaxResponse(int taxAmountCents, String regionCode, int taxRateBps) {
        static TaxResponse taxResponse(int taxAmountCents, String regionCode, int taxRateBps) {
            return new TaxResponse(taxAmountCents, regionCode, taxRateBps);
        }
    }

    Promise<TaxResponse> calculateTax(TaxRequest request);

    @FunctionalInterface
    interface LoadTaxRate {
        Promise<Option<Integer>> rateBps(String regionCode);

        static LoadTaxRate loadTaxRate(@Sql SqlConnector db) {
            return regionCode -> db.queryOptional("SELECT rate_bps FROM tax_rates WHERE region_code = ?",
                                                  row -> row.getInt("rate_bps"),
                                                  regionCode);
        }
    }

    static TaxSlice taxSlice(LoadTaxRate loadTaxRate) {
        record taxSlice(LoadTaxRate loadTaxRate) implements TaxSlice {
            @Override
            public Promise<TaxResponse> calculateTax(TaxRequest request) {
                var regionCode = request.regionCode();

                return loadTaxRate.rateBps(regionCode)
                                  .map(maybeRate -> resolveTax(request, maybeRate));
            }

            private static TaxResponse resolveTax(TaxRequest request, Option<Integer> maybeRate) {
                return maybeRate.map(bps -> taxFor(request, bps))
                                .or(zeroTax(request));
            }

            private static TaxResponse taxFor(TaxRequest request, int rateBps) {
                return new TaxResponse(request.amountCents() * rateBps / 10000, request.regionCode(), rateBps);
            }

            private static TaxResponse zeroTax(TaxRequest request) {
                return new TaxResponse(0, request.regionCode(), 0);
            }
        }

        return new taxSlice(loadTaxRate);
    }
}

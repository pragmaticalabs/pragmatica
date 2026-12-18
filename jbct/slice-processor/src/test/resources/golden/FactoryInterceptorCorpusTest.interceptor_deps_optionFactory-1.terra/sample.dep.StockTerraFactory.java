package sample.dep;
public final class StockTerraFactory implements org.pragmatica.terra.TerraFactory<Stock> {
public String artifact() { return "test:app-stock:1"; }
public Class<Stock> sliceType() { return Stock.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<Stock> create(org.pragmatica.terra.TerraContext ctx) {
return StockFactory.stock(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(Stock slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

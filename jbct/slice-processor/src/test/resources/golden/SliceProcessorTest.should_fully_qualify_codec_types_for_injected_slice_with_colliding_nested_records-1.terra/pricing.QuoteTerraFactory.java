package pricing;
public final class QuoteTerraFactory implements org.pragmatica.terra.TerraFactory<Quote> {
public String artifact() { return "test:app-quote:1"; }
public Class<Quote> sliceType() { return Quote.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<Quote> create(org.pragmatica.terra.TerraContext ctx) {
return QuoteFactory.quote(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(Quote slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

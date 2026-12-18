package com.example.injectedslice;
public final class QuoteSliceTerraFactory implements org.pragmatica.terra.TerraFactory<QuoteSlice> {
public String artifact() { return "test:app-quote-slice:1"; }
public Class<QuoteSlice> sliceType() { return QuoteSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<QuoteSlice> create(org.pragmatica.terra.TerraContext ctx) {
return QuoteSliceFactory.quoteSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(QuoteSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

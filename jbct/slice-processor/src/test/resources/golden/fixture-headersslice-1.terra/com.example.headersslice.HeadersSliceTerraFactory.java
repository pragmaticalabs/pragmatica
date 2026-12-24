package com.example.headersslice;
public final class HeadersSliceTerraFactory implements org.pragmatica.terra.TerraFactory<HeadersSlice> {
public String artifact() { return "test:app-headers-slice:1"; }
public Class<HeadersSlice> sliceType() { return HeadersSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<HeadersSlice> create(org.pragmatica.terra.TerraContext ctx) {
return HeadersSliceFactory.headersSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(HeadersSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

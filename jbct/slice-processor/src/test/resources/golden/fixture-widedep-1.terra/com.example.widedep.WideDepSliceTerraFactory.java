package com.example.widedep;
public final class WideDepSliceTerraFactory implements org.pragmatica.terra.TerraFactory<WideDepSlice> {
public String artifact() { return "test:app-wide-dep-slice:1"; }
public Class<WideDepSlice> sliceType() { return WideDepSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<WideDepSlice> create(org.pragmatica.terra.TerraContext ctx) {
return WideDepSliceFactory.wideDepSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(WideDepSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

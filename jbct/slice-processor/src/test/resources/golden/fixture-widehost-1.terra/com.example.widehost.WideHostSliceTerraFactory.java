package com.example.widehost;
public final class WideHostSliceTerraFactory implements org.pragmatica.terra.TerraFactory<WideHostSlice> {
public String artifact() { return "test:app-wide-host-slice:1"; }
public Class<WideHostSlice> sliceType() { return WideHostSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(com.example.widedep.WideDepSlice.class); }
public org.pragmatica.lang.Promise<WideHostSlice> create(org.pragmatica.terra.TerraContext ctx) {
return WideHostSliceFactory.wideHostSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(WideHostSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

package com.example.wireform;
public final class WireFormSliceTerraFactory implements org.pragmatica.terra.TerraFactory<WireFormSlice> {
public String artifact() { return "test:app-wire-form-slice:1"; }
public Class<WireFormSlice> sliceType() { return WireFormSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<WireFormSlice> create(org.pragmatica.terra.TerraContext ctx) {
return WireFormSliceFactory.wireFormSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(WireFormSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

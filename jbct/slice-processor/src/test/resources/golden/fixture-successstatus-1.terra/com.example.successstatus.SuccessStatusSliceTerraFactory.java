package com.example.successstatus;
public final class SuccessStatusSliceTerraFactory implements org.pragmatica.terra.TerraFactory<SuccessStatusSlice> {
public String artifact() { return "test:app-success-status-slice:1"; }
public Class<SuccessStatusSlice> sliceType() { return SuccessStatusSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<SuccessStatusSlice> create(org.pragmatica.terra.TerraContext ctx) {
return SuccessStatusSliceFactory.successStatusSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(SuccessStatusSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

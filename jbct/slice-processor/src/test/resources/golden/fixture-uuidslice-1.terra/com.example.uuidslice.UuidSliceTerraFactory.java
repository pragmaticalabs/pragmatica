package com.example.uuidslice;
public final class UuidSliceTerraFactory implements org.pragmatica.terra.TerraFactory<UuidSlice> {
public String artifact() { return "test:app-uuid-slice:1"; }
public Class<UuidSlice> sliceType() { return UuidSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<UuidSlice> create(org.pragmatica.terra.TerraContext ctx) {
return UuidSliceFactory.uuidSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(UuidSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

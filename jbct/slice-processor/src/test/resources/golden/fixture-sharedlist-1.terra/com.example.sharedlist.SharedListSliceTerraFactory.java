package com.example.sharedlist;
public final class SharedListSliceTerraFactory implements org.pragmatica.terra.TerraFactory<SharedListSlice> {
public String artifact() { return "test:app-shared-list-slice:1"; }
public Class<SharedListSlice> sliceType() { return SharedListSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<SharedListSlice> create(org.pragmatica.terra.TerraContext ctx) {
return SharedListSliceFactory.sharedListSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(SharedListSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

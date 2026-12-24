package com.example.callerleaf;
public final class LeafSliceTerraFactory implements org.pragmatica.terra.TerraFactory<LeafSlice> {
public String artifact() { return "test:app-leaf-slice:1"; }
public Class<LeafSlice> sliceType() { return LeafSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<LeafSlice> create(org.pragmatica.terra.TerraContext ctx) {
return LeafSliceFactory.leafSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(LeafSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

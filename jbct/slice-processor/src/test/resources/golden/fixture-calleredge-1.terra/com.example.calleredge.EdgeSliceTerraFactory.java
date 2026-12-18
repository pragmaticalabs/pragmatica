package com.example.calleredge;
public final class EdgeSliceTerraFactory implements org.pragmatica.terra.TerraFactory<EdgeSlice> {
public String artifact() { return "test:app-edge-slice:1"; }
public Class<EdgeSlice> sliceType() { return EdgeSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(com.example.callermid.MidSlice.class); }
public org.pragmatica.lang.Promise<EdgeSlice> create(org.pragmatica.terra.TerraContext ctx) {
return EdgeSliceFactory.edgeSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(EdgeSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

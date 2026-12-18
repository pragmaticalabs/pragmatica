package com.example.pathbody;
public final class PathBodySliceTerraFactory implements org.pragmatica.terra.TerraFactory<PathBodySlice> {
public String artifact() { return "test:app-path-body-slice:1"; }
public Class<PathBodySlice> sliceType() { return PathBodySlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<PathBodySlice> create(org.pragmatica.terra.TerraContext ctx) {
return PathBodySliceFactory.pathBodySlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(PathBodySlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

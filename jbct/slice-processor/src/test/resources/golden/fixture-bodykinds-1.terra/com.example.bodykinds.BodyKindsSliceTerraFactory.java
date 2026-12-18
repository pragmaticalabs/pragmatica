package com.example.bodykinds;
public final class BodyKindsSliceTerraFactory implements org.pragmatica.terra.TerraFactory<BodyKindsSlice> {
public String artifact() { return "test:app-body-kinds-slice:1"; }
public Class<BodyKindsSlice> sliceType() { return BodyKindsSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<BodyKindsSlice> create(org.pragmatica.terra.TerraContext ctx) {
return BodyKindsSliceFactory.bodyKindsSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(BodyKindsSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

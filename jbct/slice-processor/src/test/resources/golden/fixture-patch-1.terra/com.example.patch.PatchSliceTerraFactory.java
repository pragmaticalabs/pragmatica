package com.example.patch;
public final class PatchSliceTerraFactory implements org.pragmatica.terra.TerraFactory<PatchSlice> {
public String artifact() { return "test:app-patch-slice:1"; }
public Class<PatchSlice> sliceType() { return PatchSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<PatchSlice> create(org.pragmatica.terra.TerraContext ctx) {
return PatchSliceFactory.patchSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(PatchSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

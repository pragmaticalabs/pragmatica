package com.example.versionedslice;
public final class VersionedSliceTerraFactory implements org.pragmatica.terra.TerraFactory<VersionedSlice> {
public String artifact() { return "test:app-versioned-slice:1"; }
public Class<VersionedSlice> sliceType() { return VersionedSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<VersionedSlice> create(org.pragmatica.terra.TerraContext ctx) {
return VersionedSliceFactory.versionedSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(VersionedSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

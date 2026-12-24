package com.example.runtimecodecs;
public final class PlatformTypesSliceTerraFactory implements org.pragmatica.terra.TerraFactory<PlatformTypesSlice> {
public String artifact() { return "test:app-platform-types-slice:1"; }
public Class<PlatformTypesSlice> sliceType() { return PlatformTypesSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<PlatformTypesSlice> create(org.pragmatica.terra.TerraContext ctx) {
return PlatformTypesSliceFactory.platformTypesSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(PlatformTypesSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

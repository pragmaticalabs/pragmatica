package com.example.bodycodec;
public final class BodyCodecSliceTerraFactory implements org.pragmatica.terra.TerraFactory<BodyCodecSlice> {
public String artifact() { return "test:app-body-codec-slice:1"; }
public Class<BodyCodecSlice> sliceType() { return BodyCodecSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<BodyCodecSlice> create(org.pragmatica.terra.TerraContext ctx) {
return BodyCodecSliceFactory.bodyCodecSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(BodyCodecSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

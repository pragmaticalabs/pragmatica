package com.example.callermid;
public final class MidSliceTerraFactory implements org.pragmatica.terra.TerraFactory<MidSlice> {
public String artifact() { return "test:app-mid-slice:1"; }
public Class<MidSlice> sliceType() { return MidSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(com.example.callerleaf.LeafSlice.class); }
public org.pragmatica.lang.Promise<MidSlice> create(org.pragmatica.terra.TerraContext ctx) {
return MidSliceFactory.midSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(MidSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

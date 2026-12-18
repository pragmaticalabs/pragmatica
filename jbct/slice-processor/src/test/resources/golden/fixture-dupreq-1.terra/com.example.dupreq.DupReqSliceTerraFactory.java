package com.example.dupreq;
public final class DupReqSliceTerraFactory implements org.pragmatica.terra.TerraFactory<DupReqSlice> {
public String artifact() { return "test:app-dup-req-slice:1"; }
public Class<DupReqSlice> sliceType() { return DupReqSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<DupReqSlice> create(org.pragmatica.terra.TerraContext ctx) {
return DupReqSliceFactory.dupReqSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(DupReqSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

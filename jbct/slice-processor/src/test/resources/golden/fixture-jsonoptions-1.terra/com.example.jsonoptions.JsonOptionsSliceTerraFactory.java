package com.example.jsonoptions;
public final class JsonOptionsSliceTerraFactory implements org.pragmatica.terra.TerraFactory<JsonOptionsSlice> {
public String artifact() { return "test:app-json-options-slice:1"; }
public Class<JsonOptionsSlice> sliceType() { return JsonOptionsSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<JsonOptionsSlice> create(org.pragmatica.terra.TerraContext ctx) {
return JsonOptionsSliceFactory.jsonOptionsSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(JsonOptionsSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

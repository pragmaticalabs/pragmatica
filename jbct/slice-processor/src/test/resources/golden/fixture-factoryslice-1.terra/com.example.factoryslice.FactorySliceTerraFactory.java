package com.example.factoryslice;
public final class FactorySliceTerraFactory implements org.pragmatica.terra.TerraFactory<FactorySlice> {
public String artifact() { return "test:app-factory-slice:1"; }
public Class<FactorySlice> sliceType() { return FactorySlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<FactorySlice> create(org.pragmatica.terra.TerraContext ctx) {
return FactorySliceFactory.factorySlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(FactorySlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

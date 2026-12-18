package com.example.testslice;
public final class TestSliceTerraFactory implements org.pragmatica.terra.TerraFactory<TestSlice> {
public String artifact() { return "test:app-test-slice:1"; }
public Class<TestSlice> sliceType() { return TestSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<TestSlice> create(org.pragmatica.terra.TerraContext ctx) {
return TestSliceFactory.testSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(TestSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

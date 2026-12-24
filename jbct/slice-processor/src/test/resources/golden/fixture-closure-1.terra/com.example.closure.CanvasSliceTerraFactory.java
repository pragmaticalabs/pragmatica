package com.example.closure;
public final class CanvasSliceTerraFactory implements org.pragmatica.terra.TerraFactory<CanvasSlice> {
public String artifact() { return "test:app-canvas-slice:1"; }
public Class<CanvasSlice> sliceType() { return CanvasSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<CanvasSlice> create(org.pragmatica.terra.TerraContext ctx) {
return CanvasSliceFactory.canvasSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(CanvasSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

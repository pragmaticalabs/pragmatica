package com.example.pathbodysnake;
public final class SnakeSliceTerraFactory implements org.pragmatica.terra.TerraFactory<SnakeSlice> {
public String artifact() { return "test:app-snake-slice:1"; }
public Class<SnakeSlice> sliceType() { return SnakeSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<SnakeSlice> create(org.pragmatica.terra.TerraContext ctx) {
return SnakeSliceFactory.snakeSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(SnakeSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

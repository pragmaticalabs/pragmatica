package com.example.collisionslice;
public final class CollisionSliceTerraFactory implements org.pragmatica.terra.TerraFactory<CollisionSlice> {
public String artifact() { return "test:app-collision-slice:1"; }
public Class<CollisionSlice> sliceType() { return CollisionSlice.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<CollisionSlice> create(org.pragmatica.terra.TerraContext ctx) {
return CollisionSliceFactory.collisionSlice(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(CollisionSlice slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

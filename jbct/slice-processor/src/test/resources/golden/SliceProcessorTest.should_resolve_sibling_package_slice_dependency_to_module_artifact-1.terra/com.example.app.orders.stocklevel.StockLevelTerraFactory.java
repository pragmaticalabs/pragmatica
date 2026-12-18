package com.example.app.orders.stocklevel;
public final class StockLevelTerraFactory implements org.pragmatica.terra.TerraFactory<StockLevel> {
public String artifact() { return "com.example:app-stock-level:1"; }
public Class<StockLevel> sliceType() { return StockLevel.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<StockLevel> create(org.pragmatica.terra.TerraContext ctx) {
return StockLevelFactory.stockLevel(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(StockLevel slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

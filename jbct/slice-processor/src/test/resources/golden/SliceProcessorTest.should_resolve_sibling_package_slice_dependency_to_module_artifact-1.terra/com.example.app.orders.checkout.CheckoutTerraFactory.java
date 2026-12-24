package com.example.app.orders.checkout;
public final class CheckoutTerraFactory implements org.pragmatica.terra.TerraFactory<Checkout> {
public String artifact() { return "com.example:app-checkout:1"; }
public Class<Checkout> sliceType() { return Checkout.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(com.example.app.orders.stocklevel.StockLevel.class); }
public org.pragmatica.lang.Promise<Checkout> create(org.pragmatica.terra.TerraContext ctx) {
return CheckoutFactory.checkout(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(Checkout slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

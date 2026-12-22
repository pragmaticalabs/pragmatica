package com.example.app.eventmanagement.capacity.seatsellability;
public final class SeatSellabilityTerraFactory implements org.pragmatica.terra.TerraFactory<SeatSellability> {
public String artifact() { return "com.example:app-seat-sellability:1"; }
public Class<SeatSellability> sliceType() { return SeatSellability.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<SeatSellability> create(org.pragmatica.terra.TerraContext ctx) {
return SeatSellabilityFactory.seatSellability(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(SeatSellability slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

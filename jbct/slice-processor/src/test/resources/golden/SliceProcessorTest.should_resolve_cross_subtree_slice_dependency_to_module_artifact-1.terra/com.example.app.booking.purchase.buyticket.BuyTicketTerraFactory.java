package com.example.app.booking.purchase.buyticket;
public final class BuyTicketTerraFactory implements org.pragmatica.terra.TerraFactory<BuyTicket> {
public String artifact() { return "com.example:app-buy-ticket:1"; }
public Class<BuyTicket> sliceType() { return BuyTicket.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(com.example.app.eventmanagement.capacity.seatsellability.SeatSellability.class); }
public org.pragmatica.lang.Promise<BuyTicket> create(org.pragmatica.terra.TerraContext ctx) {
return BuyTicketFactory.buyTicket(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(BuyTicket slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

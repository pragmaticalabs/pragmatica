package test;
public final class ReservationTerraFactory implements org.pragmatica.terra.TerraFactory<Reservation> {
public String artifact() { return "test:app-reservation:1"; }
public Class<Reservation> sliceType() { return Reservation.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(pricing.Quote.class); }
public org.pragmatica.lang.Promise<Reservation> create(org.pragmatica.terra.TerraContext ctx) {
return ReservationFactory.reservation(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(Reservation slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

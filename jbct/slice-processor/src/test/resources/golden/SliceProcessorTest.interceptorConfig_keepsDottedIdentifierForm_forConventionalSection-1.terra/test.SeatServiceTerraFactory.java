package test;
public final class SeatServiceTerraFactory implements org.pragmatica.terra.TerraFactory<SeatService> {
public String artifact() { return "test:app-seat-service:1"; }
public Class<SeatService> sliceType() { return SeatService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<SeatService> create(org.pragmatica.terra.TerraContext ctx) {
return SeatServiceFactory.seatService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(SeatService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

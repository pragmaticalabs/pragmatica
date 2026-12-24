package test;
public final class CallerServiceTerraFactory implements org.pragmatica.terra.TerraFactory<CallerService> {
public String artifact() { return "test:app-caller-service:1"; }
public Class<CallerService> sliceType() { return CallerService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(external.HeadersService.class); }
public org.pragmatica.lang.Promise<CallerService> create(org.pragmatica.terra.TerraContext ctx) {
return CallerServiceFactory.callerService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(CallerService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

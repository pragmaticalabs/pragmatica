package external;
public final class HealthServiceTerraFactory implements org.pragmatica.terra.TerraFactory<HealthService> {
public String artifact() { return "test:app-health-service:1"; }
public Class<HealthService> sliceType() { return HealthService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<HealthService> create(org.pragmatica.terra.TerraContext ctx) {
return HealthServiceFactory.healthService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(HealthService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

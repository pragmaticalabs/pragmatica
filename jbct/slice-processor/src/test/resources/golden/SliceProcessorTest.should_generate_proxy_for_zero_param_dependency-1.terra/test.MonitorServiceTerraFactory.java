package test;
public final class MonitorServiceTerraFactory implements org.pragmatica.terra.TerraFactory<MonitorService> {
public String artifact() { return "test:app-monitor-service:1"; }
public Class<MonitorService> sliceType() { return MonitorService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(external.HealthService.class); }
public org.pragmatica.lang.Promise<MonitorService> create(org.pragmatica.terra.TerraContext ctx) {
return MonitorServiceFactory.monitorService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(MonitorService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

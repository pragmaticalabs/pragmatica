package test;
public final class OverloadedServiceTerraFactory implements org.pragmatica.terra.TerraFactory<OverloadedService> {
public String artifact() { return "test:app-overloaded-service:1"; }
public Class<OverloadedService> sliceType() { return OverloadedService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(external.ManyOps.class); }
public org.pragmatica.lang.Promise<OverloadedService> create(org.pragmatica.terra.TerraContext ctx) {
return OverloadedServiceFactory.overloadedService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(OverloadedService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

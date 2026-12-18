package test;
public final class MixedServiceTerraFactory implements org.pragmatica.terra.TerraFactory<MixedService> {
public String artifact() { return "test:app-mixed-service:1"; }
public Class<MixedService> sliceType() { return MixedService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<MixedService> create(org.pragmatica.terra.TerraContext ctx) {
return MixedServiceFactory.mixedService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(MixedService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

package test;
public final class LookupServiceTerraFactory implements org.pragmatica.terra.TerraFactory<LookupService> {
public String artifact() { return "test:app-lookup-service:1"; }
public Class<LookupService> sliceType() { return LookupService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<LookupService> create(org.pragmatica.terra.TerraContext ctx) {
return LookupServiceFactory.lookupService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(LookupService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

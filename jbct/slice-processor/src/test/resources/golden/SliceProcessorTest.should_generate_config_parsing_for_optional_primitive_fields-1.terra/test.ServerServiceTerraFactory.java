package test;
public final class ServerServiceTerraFactory implements org.pragmatica.terra.TerraFactory<ServerService> {
public String artifact() { return "test:app-server-service:1"; }
public Class<ServerService> sliceType() { return ServerService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<ServerService> create(org.pragmatica.terra.TerraContext ctx) {
return ServerServiceFactory.serverService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(ServerService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

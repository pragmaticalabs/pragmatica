package test;
public final class UserServiceTerraFactory implements org.pragmatica.terra.TerraFactory<UserService> {
public String artifact() { return "test:app-user-service:1"; }
public Class<UserService> sliceType() { return UserService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<UserService> create(org.pragmatica.terra.TerraContext ctx) {
return UserServiceFactory.userService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(UserService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

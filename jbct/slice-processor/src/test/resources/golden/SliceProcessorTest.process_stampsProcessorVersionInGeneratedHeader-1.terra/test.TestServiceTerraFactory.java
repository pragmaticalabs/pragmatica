package test;
public final class TestServiceTerraFactory implements org.pragmatica.terra.TerraFactory<TestService> {
public String artifact() { return "test:app-test-service:1"; }
public Class<TestService> sliceType() { return TestService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<TestService> create(org.pragmatica.terra.TerraContext ctx) {
return TestServiceFactory.testService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(TestService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

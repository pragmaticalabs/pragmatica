package sample;
public final class HelloTerraFactory implements org.pragmatica.terra.TerraFactory<Hello> {
public String artifact() { return "test:app-hello:1"; }
public Class<Hello> sliceType() { return Hello.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<Hello> create(org.pragmatica.terra.TerraContext ctx) {
return HelloFactory.hello(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(Hello slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

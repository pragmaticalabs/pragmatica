package test;
public final class ValidatedRepositoryTerraFactory implements org.pragmatica.terra.TerraFactory<ValidatedRepository> {
public String artifact() { return "test:app-validated-repository:1"; }
public Class<ValidatedRepository> sliceType() { return ValidatedRepository.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<ValidatedRepository> create(org.pragmatica.terra.TerraContext ctx) {
return ValidatedRepositoryFactory.validatedRepository(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(ValidatedRepository slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

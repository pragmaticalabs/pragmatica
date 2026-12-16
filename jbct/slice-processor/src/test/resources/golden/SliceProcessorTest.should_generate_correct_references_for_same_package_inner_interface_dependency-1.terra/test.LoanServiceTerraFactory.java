package test;
public final class LoanServiceTerraFactory implements org.pragmatica.terra.TerraFactory<LoanService> {
public String artifact() { return "test:app-loan-service:1"; }
public Class<LoanService> sliceType() { return LoanService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<LoanService> create(org.pragmatica.terra.TerraContext ctx) {
return LoanServiceFactory.loanService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(LoanService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

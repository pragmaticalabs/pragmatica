package test;
public final class PaymentServiceTerraFactory implements org.pragmatica.terra.TerraFactory<PaymentService> {
public String artifact() { return "com.example:app-payment-service:1"; }
public Class<PaymentService> sliceType() { return PaymentService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(external.PaymentGateway.Processor.class); }
public org.pragmatica.lang.Promise<PaymentService> create(org.pragmatica.terra.TerraContext ctx) {
return PaymentServiceFactory.paymentService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(PaymentService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
org.pragmatica.lang.Result.unitResult()
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

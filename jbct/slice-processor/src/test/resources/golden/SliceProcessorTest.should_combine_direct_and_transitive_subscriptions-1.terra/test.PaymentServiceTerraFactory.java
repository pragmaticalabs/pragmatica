package test;
public final class PaymentServiceTerraFactory implements org.pragmatica.terra.TerraFactory<PaymentService> {
public String artifact() { return "test:app-payment-service:1"; }
public Class<PaymentService> sliceType() { return PaymentService.class; }
public java.util.List<Class<?>> dependencies() { return java.util.List.of(); }
public org.pragmatica.lang.Promise<PaymentService> create(org.pragmatica.terra.TerraContext ctx) {
return PaymentServiceFactory.paymentService(ctx); }
public org.pragmatica.lang.Result<org.pragmatica.lang.Unit> bind(PaymentService slice, org.pragmatica.terra.TerraContext ctx) {
return org.pragmatica.lang.Result.allOf(java.util.List.of(
ctx.subscribe("messaging.payment-events", test.dto.PaymentEvent.class, event -> slice.onPaymentReceived(event).mapToUnit()),
ctx.step("listener", test.steps.OrderListener.class).flatMap(step -> ctx.subscribe("messaging.order-events", test.dto.OrderEvent.class, event -> step.onOrderPlaced(event).mapToUnit()))
)).map(_ -> org.pragmatica.lang.Unit.unit()); }
}

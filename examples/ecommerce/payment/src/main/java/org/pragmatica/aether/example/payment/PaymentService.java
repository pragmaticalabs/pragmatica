package org.pragmatica.aether.example.payment;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Currency;
import java.util.Random;

import org.pragmatica.aether.example.shared.CustomerId;
import org.pragmatica.aether.example.shared.Money;
import org.pragmatica.aether.example.shared.OrderId;
import org.pragmatica.aether.resource.db.RowMapper;
import org.pragmatica.aether.resource.db.Sql;
import org.pragmatica.aether.resource.db.SqlConnector;
import org.pragmatica.aether.slice.annotation.Slice;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.utility.IdGenerator;


@Slice
public interface PaymentService {
    record ProcessPaymentRequest(OrderId orderId, CustomerId customerId, Money amount, PaymentMethod paymentMethod) {
        public static ProcessPaymentRequest processPaymentRequest(OrderId orderId,
                                                                  CustomerId customerId,
                                                                  Money amount,
                                                                  PaymentMethod paymentMethod) {
            return new ProcessPaymentRequest(orderId, customerId, amount, paymentMethod);
        }
    }

    record RefundRequest(String transactionId, Option<Money> partialAmount, String reason) {
        public static RefundRequest fullRefund(String transactionId, String reason) {
            return new RefundRequest(transactionId, Option.empty(), reason);
        }

        public static RefundRequest partialRefund(String transactionId, Money amount, String reason) {
            return new RefundRequest(transactionId, Option.some(amount), reason);
        }
    }

    record PaymentResult(String transactionId,
                         OrderId orderId,
                         Money amount,
                         Option<String> cardType,
                         Option<String> maskedCard,
                         Instant processedAt,
                         PaymentStatus status) {
        public enum PaymentStatus {
            AUTHORIZED,
            CAPTURED,
            PENDING_CAPTURE
        }

        public static PaymentResult authorized(OrderId orderId, Money amount, PaymentMethod method) {
            return new PaymentResult(IdGenerator.generate("TXN"),
                                     orderId,
                                     amount,
                                     Option.some(method.cardType()),
                                     Option.some(method.maskedNumber()),
                                     Instant.now(),
                                     PaymentStatus.AUTHORIZED);
        }

        public PaymentResult capture() {
            return new PaymentResult(transactionId,
                                     orderId,
                                     amount,
                                     cardType,
                                     maskedCard,
                                     Instant.now(),
                                     PaymentStatus.CAPTURED);
        }
    }

    record RefundResult(String refundId, String originalTransactionId, Money refundedAmount, Instant processedAt) {
        public static RefundResult refundResult(String originalTransactionId, Money amount) {
            return new RefundResult(IdGenerator.generate("REF"), originalTransactionId, amount, Instant.now());
        }
    }

    record PaymentMethod(String cardNumber, String expiryMonth, String expiryYear, String cvv, String cardholderName) {
        private static final Fn1<Cause, String> INVALID_CARD = Causes.forOneValue("Invalid card number: %s");
        private static final Fn1<Cause, String> INVALID_EXPIRY = Causes.forOneValue("Invalid expiry: %s");
        private static final Fn1<Cause, String> INVALID_CVV = Causes.forOneValue("Invalid CVV: %s");

        public static Result<PaymentMethod> paymentMethod(String cardNumber,
                                                          String expiryMonth,
                                                          String expiryYear,
                                                          String cvv,
                                                          String cardholderName) {
            return Result.all(validateCardNumber(cardNumber),
                              validateExpiry(expiryMonth, expiryYear),
                              validateCvv(cvv),
                              Verify.ensure(cardholderName,
                                            Verify.Is::notBlank,
                                            Causes.forOneValue("Invalid cardholder name: %s")))
                         .map((card, _, validCvv, name) -> new PaymentMethod(card,
                                                                             expiryMonth,
                                                                             expiryYear,
                                                                             validCvv,
                                                                             name));
        }

        private static Result<String> validateCardNumber(String number) {
            return Verify.ensure(number, Verify.Is::notBlank, INVALID_CARD)
                         .map(n -> n.replaceAll("\\s+", ""))
                         .filter(INVALID_CARD, PaymentMethod::isValidCardNumber);
        }

        private static boolean isValidCardNumber(String number) {
            if (!number.matches("\\d{13,19}")) return false;

            return luhnCheck(number);
        }

        private static boolean luhnCheck(String number) {
            int sum = 0;
            boolean alternate = false;

            for (int i = number.length() - 1; i >= 0; i--) {
                int n = Character.digit(number.charAt(i), 10);

                if (alternate) {
                    n *= 2;
                    if (n > 9) n -= 9;
                }

                sum += n;
                alternate = !alternate;
            }

            return sum % 10 == 0;
        }

        private static Result<String> validateExpiry(String month, String year) {
            var combined = month + "/" + year;

            return Verify.ensure(month,
                                 Verify.Is::matches,
                                 "\\d{2}",
                                 _ -> INVALID_EXPIRY.apply(combined))
                         .flatMap(_ -> Verify.ensure(year,
                                                     Verify.Is::matches,
                                                     "\\d{2,4}",
                                                     _ -> INVALID_EXPIRY.apply(combined)))
                         .map(_ -> combined);
        }

        private static Result<String> validateCvv(String cvv) {
            return Verify.ensure(cvv, Verify.Is::matches, "\\d{3,4}", INVALID_CVV);
        }

        public String maskedNumber() {
            return "**** **** **** " + cardNumber.substring(cardNumber.length() - 4);
        }

        public String cardType() {
            return switch (cardNumber.charAt(0)) {
                case '4' -> "Visa";
                case '5' -> "Mastercard";
                case '3' -> "Amex";
                case '6' -> "Discover";
                default -> "Unknown";
            };
        }
    }

    sealed interface PaymentError extends Cause {
        record Declined(String reason) implements PaymentError {
            @Override
            public String message() {
                return "Payment declined: " + reason;
            }
        }

        record TransactionNotFound(String transactionId) implements PaymentError {
            @Override
            public String message() {
                return "Transaction not found: " + transactionId;
            }
        }

        record RefundExceedsOriginal(Money requested, Money original) implements PaymentError {
            @Override
            public String message() {
                return "Refund amount " + requested + " exceeds original payment " + original;
            }
        }

        record InvalidAmount(String reason) implements PaymentError {
            @Override
            public String message() {
                return "Invalid payment amount: " + reason;
            }
        }

        record FraudSuspected() implements PaymentError {
            @Override
            public String message() {
                return "Payment flagged for potential fraud - manual review required";
            }
        }

        record ProcessingFailed(Throwable cause) implements PaymentError {
            @Override
            public String clientMessage() {
                return "Payment processing failed";
            }

            @Override
            public String message() {
                return "Payment processing failed: " + cause.getMessage();
            }
        }
    }

    Promise<PaymentResult> processPayment(ProcessPaymentRequest request);
    Promise<RefundResult> processRefund(RefundRequest request);

    String INSERT_TRANSACTION = """
        INSERT INTO transactions (transaction_id, order_id, customer_id, amount_cents, currency, card_type, masked_card, status)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?)""";

    String SELECT_TRANSACTION = """
        SELECT transaction_id, order_id, customer_id, amount_cents, currency, card_type, masked_card, status
        FROM transactions WHERE transaction_id = ?""";

    @FunctionalInterface
    interface LoadTransaction {
        Promise<Option<PaymentResult>> byId(String transactionId);

        static LoadTransaction loadTransaction(@Sql SqlConnector db) {
            return transactionId -> db.queryOptional(SELECT_TRANSACTION, LoadTransaction::mapTransaction, transactionId);
        }

        private static Result<PaymentResult> mapTransaction(RowMapper.RowAccessor row) {
            return Result.all(row.getString("transaction_id"),
                              row.getString("order_id"),
                              row.getInt("amount_cents"),
                              row.getString("currency"),
                              row.getOptional("card_type", String.class),
                              row.getOptional("masked_card", String.class),
                              row.getString("status"))
                         .flatMap(LoadTransaction::buildPaymentResult);
        }

        private static Result<PaymentResult> buildPaymentResult(String txnId,
                                                                String orderId,
                                                                int amountCents,
                                                                String currency,
                                                                Option<String> cardType,
                                                                Option<String> maskedCard,
                                                                String status) {
            return Result.all(OrderId.orderId(orderId),
                              Money.money(BigDecimal.valueOf(amountCents, 2),
                                          Currency.getInstance(currency)))
                         .map((oid, amount) -> new PaymentResult(txnId,
                                                                 oid,
                                                                 amount,
                                                                 cardType,
                                                                 maskedCard,
                                                                 Instant.now(),
                                                                 PaymentResult.PaymentStatus.valueOf(status)));
        }
    }

    @FunctionalInterface
    interface PersistTransaction {
        Promise<PaymentResult> persist(PaymentResult result);

        static PersistTransaction persistTransaction(@Sql SqlConnector db) {
            return result -> insert(db, result);
        }

        private static Promise<PaymentResult> insert(SqlConnector db, PaymentResult result) {
            var amountCents = result.amount().amount().movePointRight(2).intValue();

            return db.update(INSERT_TRANSACTION,
                             result.transactionId(),
                             result.orderId().value(),
                             "",
                             amountCents,
                             result.amount().currency().getCurrencyCode(),
                             result.cardType().or(""),
                             result.maskedCard().or(""),
                             result.status().name())
                     .map(_ -> result);
        }
    }

    @FunctionalInterface
    interface PersistRefund {
        Promise<RefundResult> persist(String originalTransactionId, Money refundAmount);

        static PersistRefund persistRefund(@Sql SqlConnector db) {
            return (originalTransactionId, refundAmount) -> insert(db, originalTransactionId, refundAmount);
        }

        private static Promise<RefundResult> insert(SqlConnector db, String originalTransactionId, Money refundAmount) {
            var refund = RefundResult.refundResult(originalTransactionId, refundAmount);
            var amountCents = refundAmount.amount().movePointRight(2).intValue();

            return db.update(INSERT_TRANSACTION,
                             refund.refundId(),
                             "",
                             "",
                             amountCents,
                             refundAmount.currency().getCurrencyCode(),
                             "REFUND",
                             "",
                             "REFUNDED")
                     .map(_ -> refund);
        }
    }

    static PaymentService paymentService(LoadTransaction loadTransaction,
                                         PersistTransaction persistTransaction,
                                         PersistRefund persistRefund) {
        record paymentService(LoadTransaction loadTransaction,
                              PersistTransaction persistTransaction,
                              PersistRefund persistRefund,
                              Random random) implements PaymentService {
            private static final double DECLINE_RATE = 0.05;
            private static final long FRAUD_CHECK_DELAY_MS = 100;

            @Override
            public Promise<PaymentResult> processPayment(ProcessPaymentRequest request) {
                return simulateFraudCheck().flatMap(_ -> validatePaymentAmount(request.amount()))
                                         .flatMap(_ -> simulateAuthorization(request))
                                         .flatMap(persistTransaction::persist);
            }

            @Override
            public Promise<RefundResult> processRefund(RefundRequest request) {
                return loadTransaction.byId(request.transactionId())
                                      .flatMap(opt -> opt.toResult(new PaymentError.TransactionNotFound(request.transactionId()))
                                                         .async())
                                      .flatMap(original -> validateRefundAmount(request, original).async())
                                      .flatMap(refundAmount -> persistRefund.persist(request.transactionId(),
                                                                                     refundAmount));
            }

            private Result<Money> validateRefundAmount(RefundRequest request, PaymentResult original) {
                var refundAmount = request.partialAmount().or(original.amount());

                return original.amount()
                               .isGreaterThan(refundAmount)
                               .flatMap(isGreater -> isGreater || refundAmount.amount()
                                                                              .equals(original.amount().amount())
                                                     ? Result.success(refundAmount)
                                                     : new PaymentError.RefundExceedsOriginal(refundAmount,
                                                                                              original.amount()).result());
            }

            private Promise<Unit> simulateFraudCheck() {
                try {
                    Thread.sleep(FRAUD_CHECK_DELAY_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();

                    return new PaymentError.ProcessingFailed(e).promise();
                }

                return Promise.success(Unit.unit());
            }

            private Promise<Money> validatePaymentAmount(Money amount) {
                if (amount.isZero()) {
                    return new PaymentError.InvalidAmount("Amount cannot be zero").promise();
                }

                if (amount.amount().compareTo(BigDecimal.valueOf(50000)) > 0) {
                    return new PaymentError.InvalidAmount("Amount exceeds maximum ($50,000)").promise();
                }

                return Promise.success(amount);
            }

            private Promise<PaymentResult> simulateAuthorization(ProcessPaymentRequest request) {
                if (random.nextDouble() < DECLINE_RATE) {
                    return new PaymentError.Declined("Card declined by issuer").promise();
                }

                return checkCardNumber(request);
            }

            private Promise<PaymentResult> checkCardNumber(ProcessPaymentRequest request) {
                var cardNumber = request.paymentMethod().cardNumber();

                if (cardNumber.endsWith("0000")) {
                    return new PaymentError.Declined("Insufficient funds").promise();
                }

                if (cardNumber.endsWith("1111")) {
                    return new PaymentError.Declined("Card expired").promise();
                }

                if (cardNumber.endsWith("2222")) {
                    return new PaymentError.FraudSuspected().promise();
                }

                return Promise.success(PaymentResult.authorized(request.orderId(),
                                                                request.amount(),
                                                                request.paymentMethod())
                                                    .capture());
            }
        }

        return new paymentService(loadTransaction, persistTransaction, persistRefund, new Random());
    }
}

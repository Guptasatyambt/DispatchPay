package org.myorg.dispatchpay.voice;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.myorg.dispatchpay.dispatch.DispatchService;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.order.OrderService;
import org.myorg.dispatchpay.payment.CashReceiptService;
import org.myorg.dispatchpay.payment.ChequeReceiptService;
import org.myorg.dispatchpay.payment.PaymentClaimService;
import org.myorg.dispatchpay.payment.PaymentMethod;
import org.myorg.dispatchpay.platform.pagination.PageQuery;
import org.myorg.dispatchpay.receivable.StatementService;
import org.myorg.dispatchpay.stock.StockMovementType;
import org.myorg.dispatchpay.stock.StockService;
import org.springframework.stereotype.Component;

/**
 * The allowlisted use cases a confirmed proposal may run, one typed handler per intent. Each calls the
 * same application service as the manual endpoint, with the confirming member's access, so every
 * permission, scope and business rule applies unchanged. Orders and dispatches are created as drafts;
 * confirming them stays a manual step. Queries are read with the reading member's access.
 */
@Component
class VoiceIntentHandlers {

    static final String NOTE = "Voice command";

    /** What an executed proposal created. */
    record Result(String type, UUID id) {
    }

    private final OrderService orders;
    private final DispatchService dispatches;
    private final CashReceiptService cashReceipts;
    private final PaymentClaimService claims;
    private final ChequeReceiptService cheques;
    private final StockService stock;
    private final StatementService statements;
    private final VoiceCommandRepository repository;

    VoiceIntentHandlers(OrderService orders, DispatchService dispatches, CashReceiptService cashReceipts,
            PaymentClaimService claims, ChequeReceiptService cheques, StockService stock,
            StatementService statements, VoiceCommandRepository repository) {
        this.orders = orders;
        this.dispatches = dispatches;
        this.cashReceipts = cashReceipts;
        this.claims = claims;
        this.cheques = cheques;
        this.stock = stock;
        this.statements = statements;
        this.repository = repository;
    }

    /** Runs the confirmed proposal; inside the confirm command's transaction. */
    Result execute(BusinessAccess access, VoiceIntent intent, Proposal p) {
        return switch (intent) {
            case CREATE_ORDER -> {
                List<OrderService.LineInput> lines = new ArrayList<>();
                for (int i = 0; i < p.items(); i++) {
                    String rate = p.value(item(i, "rate"));
                    lines.add(new OrderService.LineInput(uuid(p, item(i, "product")),
                            new BigDecimal(p.value(item(i, "quantity"))), p.value(item(i, "unit")),
                            rate == null ? null : Long.valueOf(rate), null, null));
                }
                yield new Result("ORDER", orders.create(access, new OrderService.NewOrder(uuid(p, "customer"),
                        uuid(p, "godown"), date(p, "requestedDate"), date(p, "promisedDate"), NOTE, lines,
                        List.of())).id());
            }
            case CREATE_DISPATCH -> new Result("DISPATCH", dispatch(access, p));
            case RECORD_CASH_RECEIPT -> new Result("CASH_RECEIPT", cashReceipts.record(access,
                    new CashReceiptService.NewCashReceipt(uuid(p, "customer"), Long.valueOf(p.value("amount")),
                            date(p, "receivedOn"), NOTE, null, List.of())).id());
            case SUBMIT_PAYMENT_CLAIM -> new Result("PAYMENT_CLAIM", claims.submit(access,
                    new PaymentClaimService.NewPaymentClaim(uuid(p, "customer"),
                            PaymentMethod.valueOf(p.value("method")), Long.valueOf(p.value("amount")),
                            date(p, "paidOn"), p.value("reference"), NOTE, List.of())).id());
            case RECORD_CHEQUE -> new Result("CHEQUE", cheques.record(access,
                    new ChequeReceiptService.NewChequeReceipt(uuid(p, "customer"), Long.valueOf(p.value("amount")),
                            p.value("chequeNumber"), date(p, "chequeDate"), p.value("bankName"), null, null, NOTE,
                            null)).id());
            case RECORD_STOCK_INWARD -> {
                List<StockService.LineInput> lines = new ArrayList<>();
                for (int i = 0; i < p.items(); i++) {
                    lines.add(new StockService.LineInput(uuid(p, item(i, "product")),
                            new BigDecimal(p.value(item(i, "quantity"))), p.value(item(i, "unit"))));
                }
                StringBuilder note = new StringBuilder(NOTE);
                if (p.value("supplier") != null) {
                    note.append("; supplier: ").append(p.value("supplier"));
                }
                if (p.value("receivedOn") != null) {
                    note.append("; received on ").append(p.value("receivedOn"));
                }
                yield new Result("STOCK_DOCUMENT", stock.inward(access, new StockService.InwardCommand(
                        uuid(p, "godown"), StockMovementType.INWARD, null, note.toString(), lines)).id());
            }
            default -> throw new IllegalStateException(intent + " is answered, not executed");
        };
    }

    private UUID dispatch(BusinessAccess access, Proposal p) {
        DispatchService.DetailsInput details = new DispatchService.DetailsInput(NOTE, date(p, "dispatchDate"), null,
                null, null, null);
        UUID orderId = uuid(p, "order");
        if (orderId != null && p.items() == 0) {
            // Everything still to dispatch on the order.
            return orders.createDispatchDraft(access, orderId, new OrderService.DispatchDraftCommand(NOTE, null));
        }
        List<DispatchService.LineInput> lines = new ArrayList<>();
        for (int i = 0; i < p.items(); i++) {
            UUID product = uuid(p, item(i, "product"));
            UUID orderLine = orderId == null ? null : repository.orderLine(orderId, product).orElse(null);
            lines.add(new DispatchService.LineInput(product, orderLine, new BigDecimal(p.value(item(i, "quantity"))),
                    p.value(item(i, "unit"))));
        }
        UUID godown = orderId == null ? uuid(p, "godown") : orders.get(access, orderId).godownId();
        return dispatches.create(access, new DispatchService.NewDispatch(orderId, uuid(p, "customer"), godown, details,
                lines)).id();
    }

    /** The live answer of a resolved query, read with the reader's own access. */
    Object answer(BusinessAccess access, VoiceIntent intent, Proposal p) {
        return switch (intent) {
            case QUERY_OUTSTANDING -> {
                StatementService.Statement statement = statements.statement(access, uuid(p, "customer"), null, null);
                yield Map.of("customerId", statement.customerId(), "customerName", statement.customerName(),
                        "balance", statement.closingBalance());
            }
            case QUERY_STOCK_BALANCE -> stock.balances(access, uuid(p, "godown"), uuid(p, "product"), false,
                    new PageQuery(0, PageQuery.MAX_SIZE));
            case QUERY_ORDER_STATUS -> orders.get(access, uuid(p, "order"));
            default -> throw new IllegalStateException(intent + " is executed, not answered");
        };
    }

    private static String item(int index, String field) {
        return "items[" + index + "]." + field;
    }

    private static UUID uuid(Proposal p, String field) {
        String value = p.value(field);
        return value == null ? null : UUID.fromString(value);
    }

    private static LocalDate date(Proposal p, String field) {
        String value = p.value(field);
        return value == null ? null : LocalDate.parse(value);
    }
}

package org.myorg.dispatchpay;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.myorg.dispatchpay.support.CapturingEmailSender;
import org.myorg.dispatchpay.support.CapturingOtpSender;
import org.myorg.dispatchpay.support.CapturingSmsProvider;
import org.myorg.dispatchpay.support.RecordingEventHandler;
import org.myorg.dispatchpay.support.WidgetService;
import org.myorg.dispatchpay.voice.StubExtractionClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/** Full application against a shared PostgreSQL container; background schedulers are off. */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
public abstract class IntegrationTest {

    @Autowired
    protected MockMvc mockMvc;

    @Autowired
    protected JdbcClient jdbc;

    @Autowired
    protected RecordingEventHandler recordingHandler;

    @Autowired
    protected WidgetService widgetService;

    @Autowired
    protected CapturingOtpSender otpSender;

    @Autowired
    protected CapturingEmailSender emailSender;

    @Autowired
    protected StubExtractionClient extractionStub;

    @Autowired
    protected CapturingSmsProvider smsProvider;

    @BeforeEach
    void resetState() {
        jdbc.sql("""
                TRUNCATE voice_extraction_attempt, voice_command_revision, voice_command, idempotency_record, outbox_event, processed_event, rate_limit_bucket,
                         otp_challenge, refresh_token, auth_session, audit_event, worker_invitation,
                         membership_permission, membership_godown, godown, product_unit_conversion,
                         cheque_return, cheque_clearance, cheque_receipt, bank_credit, bank_statement_line,
                         bank_account,
                         matching_decision, receivable_allocation, payment_reversal, payment,
                         payment_proof, payment_claim_invoice, payment_claim, payment_number,
                         sms_attempt, sms_delivery, reminder_rule, export_job, sync_change, sync_counter, notification, credit_note_line, receivable_adjustment, credit_note, receivable_number,
         invoice_line, invoice_dispatch_link,
                         invoice_charge, invoice, sales_return_line, sales_return, sales_return_number,
                         dispatch_reversal_line, dispatch_reversal, dispatch_number, dispatch_line, dispatch,
                         sales_order_revision, sales_order_cancellation_line,
                         sales_order_cancellation, sales_order_charge, sales_order_line, sales_order,
                         sales_order_number, stock_discrepancy, stock_movement, stock_balance, stock_document,
                         product_alias, product, customer_alias, customer, import_row, import_job, business,
                         business_membership, user_account
                """).update();
        recordingHandler.reset();
        widgetService.reset();
        otpSender.reset();
        emailSender.reset();
        extractionStub.reset();
        smsProvider.reset();
    }

    protected long count(String table) {
        return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
    }

    /**
     * Deletes the invoice DispatchPay issued when the dispatch was confirmed, as for a dispatch
     * confirmed before dispatches were invoiced automatically, so tests can link it by hand.
     */
    protected void removeIssuedInvoice(UUID dispatchId) {
        for (UUID invoiceId : jdbc.sql("""
                        SELECT DISTINCT l.invoice_id FROM invoice_line l
                        JOIN dispatch_line d ON d.id = l.dispatch_line_id WHERE d.dispatch_id = :dispatchId
                        """)
                .param("dispatchId", dispatchId)
                .query(UUID.class)
                .list()) {
            for (String sql : List.of("DELETE FROM notification WHERE resource_id = :id",
                    "DELETE FROM invoice_line WHERE invoice_id = :id",
                    "DELETE FROM invoice_dispatch_link WHERE invoice_id = :id",
                    "DELETE FROM invoice_charge WHERE invoice_id = :id",
                    "DELETE FROM invoice WHERE id = :id")) {
                jdbc.sql(sql).param("id", invoiceId).update();
            }
        }
    }
}

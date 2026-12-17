package org.myorg.dispatchpay.reminder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.myorg.dispatchpay.support.IamClient.bearer;
import static org.myorg.dispatchpay.support.IamClient.newKey;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.myorg.dispatchpay.IntegrationTest;
import org.myorg.dispatchpay.reminder.SmsProvider.Failed;
import org.myorg.dispatchpay.support.IamClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

/**
 * M13.S03 gate: the sender re-checks the current balance, permission and consent before sending.
 * M13.S04 gate: replaying the planner or the sender never creates a duplicate reminder.
 */
class ReminderIT extends IntegrationTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final LocalDate TODAY = LocalDate.now(IST);

    @Autowired
    private ReminderDispatcher dispatcher;

    private IamClient iam;
    private JsonNode owner;
    private UUID businessId;
    private UUID soap;

    @BeforeEach
    void setUp() throws Exception {
        iam = new IamClient(mockMvc, emailSender);
        owner = iam.signIn("owner@example.test");
        businessId = iam.createBusiness(owner, "Sharma Traders");
        soap = create("/v1/products", "{\"sku\":\"SOAP-01\",\"name\":\"Lux Soap\",\"baseUnit\":\"PCS\",\"price\":1000}");
        quietHours(false);
    }

    @Test
    void aReminderGoesOutOnceToAConsentingCustomer() throws Exception {
        UUID ram = customer("ram-stores", "Ram Stores", "+91 98765 43210");
        UUID invoice = invoice(ram, 5, TODAY.plusDays(3));
        rule(owner, "[-3, 0]");

        assertThat(dispatcher.plan()).isZero();
        consent(ram, "{\"consent\":\"OPTED_IN\"}").andExpect(status().isUnprocessableContent());
        JsonNode consent = iam.read(consent(ram, "{\"consent\":\"OPTED_IN\",\"source\":\"verbal\","
                + "\"note\":\"agreed at the shop\"}").andExpect(status().isOk()));
        assertThat(consent.get("consent").asString()).isEqualTo("OPTED_IN");

        assertThat(dispatcher.plan()).isEqualTo(1);
        assertThat(dispatcher.plan()).isZero();
        assertThat(dispatcher.sendDue()).isEqualTo(1);
        assertThat(dispatcher.sendDue()).isZero();
        assertThat(dispatcher.plan()).isZero();

        assertThat(smsProvider.sent()).hasSize(1);
        SmsProvider.SmsMessage message = smsProvider.sent().getFirst();
        assertThat(message.to()).isEqualTo("919876543210");
        assertThat(message.templateId()).isEqualTo("1207161234567890123");
        assertThat(message.variables()).containsEntry("amount", "50.00").containsEntry("customer", "Ram Stores")
                .containsEntry("business", "Sharma Traders").containsEntry("dueDate", TODAY.plusDays(3).toString());
        assertThat(message.variables().get("invoice")).isEqualTo(get("/v1/invoices/" + invoice).get("number").asString());

        JsonNode feed = get("/v1/notifications?channel=SMS");
        assertThat(feed.get("channel").asString()).isEqualTo("SMS");
        assertThat(feed.at("/deliveries/0/status").asString()).isEqualTo("SENT");
        assertThat(feed.at("/deliveries/0/offsetDays").asInt()).isEqualTo(-3);
        assertThat(feed.at("/deliveries/0/attemptLog/0/outcome").asString()).isEqualTo("SENT");
        assertThat(feed.at("/deliveries/0/providerMessageId").asString()).isEqualTo("msg-1");
        // The in-app feed is unchanged.
        assertThat(get("/v1/notifications").get("channel").asString()).isEqualTo("IN_APP");
    }

    @Test
    void theSenderRechecksBalanceConsentAndPermissionBeforeSending() throws Exception {
        UUID paid = customer("paid", "Paid Up", "9876500001");
        UUID optedOut = customer("opted-out", "Opted Out", "9876500002");
        UUID managed = customer("managed", "Managed", "9876500003");
        UUID paidInvoice = invoice(paid, 2, TODAY);
        invoice(optedOut, 2, TODAY);
        invoice(managed, 2, TODAY);
        for (UUID customer : new UUID[] {paid, optedOut, managed}) {
            consent(customer, "{\"consent\":\"OPTED_IN\",\"source\":\"WRITTEN\"}").andExpect(status().isOk());
        }
        JsonNode worker = iam.signIn("worker@example.test");
        UUID workerId = iam.addWorker(owner, businessId, worker, "worker@example.test");
        grant(workerId, "[\"REMINDER_MANAGE\"]", 0);
        rule(worker, "[0]");
        assertThat(dispatcher.plan()).isEqualTo(3);

        // Between planning and sending: one invoice is paid and one customer opts out.
        postAs(owner, "/v1/cash-receipts", "{\"customerId\":\"" + paid + "\",\"amount\":2000,\"allocations\":["
                + "{\"invoiceId\":\"" + paidInvoice + "\",\"amount\":2000}]}").andExpect(status().isCreated());
        consent(optedOut, "{\"consent\":\"OPTED_OUT\"}").andExpect(status().isOk());
        assertThat(dispatcher.sendDue()).isEqualTo(1);
        assertThat(smsProvider.sent()).extracting(SmsProvider.SmsMessage::to).containsExactly("919876500003");
        assertThat(reasons()).containsExactlyInAnyOrder("PAID", "NO_CONSENT", null);

        UUID late = customer("late", "Late", "9876500004");
        invoice(late, 2, TODAY);
        consent(late, "{\"consent\":\"OPTED_IN\",\"source\":\"APP\"}").andExpect(status().isOk());
        assertThat(dispatcher.plan()).isEqualTo(1);
        // The rule's member loses the permission before the sender runs.
        grant(workerId, "[]", 1);
        assertThat(dispatcher.sendDue()).isZero();
        assertThat(jdbc.sql("SELECT reason FROM sms_delivery WHERE customer_id = :c").param("c", late)
                .query(String.class).single()).isEqualTo("NO_PERMISSION");

        iam.getScoped(worker, businessId, "/v1/notifications?channel=SMS").andExpect(status().isForbidden());
        iam.getScoped(worker, businessId, "/v1/reminder-rules").andExpect(status().isForbidden());
    }

    @Test
    void quietHoursAndTheDailyLimitHoldReminders() throws Exception {
        UUID ram = customer("ram-stores", "Ram Stores", "9876543210");
        invoice(ram, 1, TODAY);
        invoice(ram, 2, TODAY);
        consent(ram, "{\"consent\":\"OPTED_IN\",\"source\":\"VERBAL\"}").andExpect(status().isOk());
        rule(owner, "[0]");
        assertThat(dispatcher.plan()).isEqualTo(2);

        quietHours(true);
        assertThat(dispatcher.sendDue()).isZero();
        assertThat(reasons()).containsOnly("QUIET_HOURS");

        quietHours(false);
        jdbc.sql("UPDATE sms_delivery SET next_attempt_at = now() - interval '1 second'").update();
        assertThat(dispatcher.sendDue()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT status || ':' || COALESCE(reason, '') FROM sms_delivery ORDER BY status")
                .query(String.class).list()).containsExactly("HELD:DAILY_LIMIT", "SENT:");
    }

    @Test
    void temporaryFailuresAreRetriedThenTheDeliveryIsDead() throws Exception {
        UUID ram = customer("ram-stores", "Ram Stores", "9876543210");
        invoice(ram, 1, TODAY);
        consent(ram, "{\"consent\":\"OPTED_IN\",\"source\":\"VERBAL\"}").andExpect(status().isOk());
        rule(owner, "[0]");
        dispatcher.plan();
        smsProvider.answer(new Failed(true, "HTTP_503", "busy"), new Failed(true, "HTTP_503", "busy"),
                new Failed(true, "HTTP_503", "busy"));

        assertThat(dispatcher.sendDue()).isEqualTo(1);
        JsonNode retrying = get("/v1/notifications?channel=SMS").at("/deliveries/0");
        assertThat(retrying.get("status").asString()).isEqualTo("RETRYING");
        assertThat(retrying.get("attempts").asInt()).isEqualTo(1);
        // Not due yet: nothing is sent again before the backoff.
        assertThat(dispatcher.sendDue()).isZero();

        for (int i = 0; i < 2; i++) {
            jdbc.sql("UPDATE sms_delivery SET next_attempt_at = now() - interval '1 second'").update();
            assertThat(dispatcher.sendDue()).isEqualTo(1);
        }
        JsonNode dead = get("/v1/notifications?channel=SMS&status=DEAD").at("/deliveries/0");
        assertThat(dead.get("attempts").asInt()).isEqualTo(3);
        assertThat(dead.get("attemptLog")).hasSize(3);
        assertThat(dead.get("providerStatus").asString()).isEqualTo("HTTP_503");
        assertThat(dispatcher.sendDue()).isZero();
        assertThat(smsProvider.sent()).hasSize(3);
    }

    @Test
    void rulesAreValidatedVersionedAndCanBeTurnedOff() throws Exception {
        postAs(owner, "/v1/reminder-rules", "{\"name\":\"x\",\"offsets\":[0,0],\"templateId\":\"t1\"}")
                .andExpect(status().isUnprocessableContent());
        postAs(owner, "/v1/reminder-rules", "{\"name\":\"x\",\"offsets\":[400],\"templateId\":\"t1\"}")
                .andExpect(status().isUnprocessableContent());
        JsonNode rule = iam.read(postAs(owner, "/v1/reminder-rules", "{\"name\":\"Due reminders\",\"offsets\":[7,-3,0],"
                + "\"templateId\":\"t1\",\"minAmount\":500}").andExpect(status().isCreated()));
        assertThat(rule.get("offsets").toString()).isEqualTo("[-3,0,7]");
        String id = rule.get("id").asString();
        patchAs("/v1/reminder-rules/" + id, "{\"version\":5,\"active\":false}").andExpect(status().isConflict());
        JsonNode off = iam.read(patchAs("/v1/reminder-rules/" + id, "{\"version\":0,\"active\":false}")
                .andExpect(status().isOk()));
        assertThat(off.get("active").asBoolean()).isFalse();
        assertThat(get("/v1/reminder-rules")).hasSize(1);

        JsonNode settings = iam.read(putAs("/v1/reminder-settings", "{\"quietStart\":\"22:00\",\"quietEnd\":\"08:30\"}")
                .andExpect(status().isOk()));
        assertThat(settings.get("quietEnd").asString()).startsWith("08:30");
    }

    // --- helpers ----------------------------------------------------------------------------------

    /** Quiet hours around now ({@code true}) or well away from it. */
    private void quietHours(boolean now) throws Exception {
        LocalTime time = LocalTime.now(IST).truncatedTo(ChronoUnit.MINUTES);
        LocalTime start = now ? time.minusHours(1) : time.plusHours(2);
        LocalTime end = now ? time.plusHours(1) : time.plusHours(3);
        putAs("/v1/reminder-settings", "{\"quietStart\":\"" + start + "\",\"quietEnd\":\"" + end + "\"}")
                .andExpect(status().isOk());
    }

    private java.util.List<String> reasons() {
        return jdbc.sql("SELECT reason FROM sms_delivery").query(String.class).list();
    }

    private void rule(JsonNode caller, String offsets) throws Exception {
        postAs(caller, "/v1/reminder-rules", "{\"name\":\"Due\",\"offsets\":" + offsets
                + ",\"templateId\":\"1207161234567890123\"}").andExpect(status().isCreated());
    }

    private UUID customer(String username, String name, String phone) throws Exception {
        return create("/v1/customers", "{\"username\":\"" + username + "\",\"name\":\"" + name + "\",\"phone\":\""
                + phone + "\"}");
    }

    private UUID invoice(UUID customer, int quantity, LocalDate dueDate) throws Exception {
        return create("/v1/invoices", "{\"customerId\":\"" + customer + "\",\"invoiceDate\":\"" + TODAY.minusDays(10)
                + "\",\"dueDate\":\"" + dueDate + "\",\"lines\":[{\"productId\":\"" + soap + "\",\"quantity\":"
                + quantity + "}]}");
    }

    private ResultActions consent(UUID customer, String body) throws Exception {
        return putAs("/v1/customers/" + customer + "/sms-consent", body);
    }

    private void grant(UUID workerId, String permissionsJson, long version) throws Exception {
        mockMvc.perform(put("/v1/iam/workers/" + workerId + "/permissions")
                        .header("Authorization", bearer(owner))
                        .header("X-Business-Id", businessId.toString())
                        .header("Idempotency-Key", newKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"permissions\":" + permissionsJson + ",\"version\":" + version + "}"))
                .andExpect(status().isOk());
    }

    private ResultActions postAs(JsonNode caller, String path, String body) throws Exception {
        return mockMvc.perform(post(path)
                .header("Authorization", bearer(caller))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions putAs(String path, String body) throws Exception {
        return mockMvc.perform(put(path)
                .header("Authorization", bearer(owner))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions patchAs(String path, String body) throws Exception {
        return mockMvc.perform(patch(path)
                .header("Authorization", bearer(owner))
                .header("X-Business-Id", businessId.toString())
                .header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private JsonNode get(String path) throws Exception {
        return iam.read(iam.getScoped(owner, businessId, path).andExpect(status().isOk()));
    }

    private UUID create(String path, String json) throws Exception {
        return UUID.fromString(iam.read(postAs(owner, path, json).andExpect(status().isCreated())).get("id").asString());
    }
}

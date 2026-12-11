package org.myorg.dispatchpay.payment;

import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.payment.BankAccountService.BankAccountView;
import org.myorg.dispatchpay.payment.BankAccountService.NewBankAccount;
import org.myorg.dispatchpay.platform.idempotency.IdempotentCommandExecutor;
import org.myorg.dispatchpay.platform.idempotency.IdempotentRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The business's own bank accounts, selected with {@value BusinessAccess#HEADER}. Only the owner adds
 * or archives one; every change requires an {@code Idempotency-Key}.
 */
@RestController
public class BankAccountController {

    /** @param accountLast4 the last 4 digits of the account number; the full number is never stored */
    public record BankAccountRequest(String name, String bankName, String accountLast4) {
    }

    record CreatePayload(UUID businessId, NewBankAccount command) {
    }

    record ArchivePayload(UUID businessId, UUID id) {
    }

    private final BankAccountService service;
    private final IdempotentCommandExecutor idempotentExecutor;

    public BankAccountController(BankAccountService service, IdempotentCommandExecutor idempotentExecutor) {
        this.service = service;
        this.idempotentExecutor = idempotentExecutor;
    }

    /** Adds a bank account ({@code 201}); owner only. {@code 409 DUPLICATE_BANK_ACCOUNT} when the name is taken. */
    @PostMapping("/v1/bank-accounts")
    ResponseEntity<BankAccountView> create(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody BankAccountRequest body,
            BusinessAccess access) {
        NewBankAccount command = new NewBankAccount(body.name(), body.bankName(), body.accountLast4());
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "bank-accounts.create",
                idempotencyKey, new CreatePayload(access.businessId(), command));
        return idempotentExecutor
                .execute(request, BankAccountView.class, () -> service.create(access, command))
                .toResponse(HttpStatus.CREATED);
    }

    /** Bank accounts by name; archived ones only when asked. */
    @GetMapping("/v1/bank-accounts")
    List<BankAccountView> list(BusinessAccess access,
            @RequestParam(defaultValue = "false") boolean includeArchived) {
        return service.list(access, includeArchived);
    }

    /** One bank account, archived or not. */
    @GetMapping("/v1/bank-accounts/{id}")
    BankAccountView get(BusinessAccess access, @PathVariable String id) {
        return service.get(access, parse(id));
    }

    /** Stops new statement imports into the account; owner only. Archiving again changes nothing. */
    @PostMapping("/v1/bank-accounts/{id}/archive")
    ResponseEntity<BankAccountView> archive(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @PathVariable String id,
            BusinessAccess access) {
        UUID accountId = parse(id);
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "bank-accounts.archive",
                idempotencyKey, new ArchivePayload(access.businessId(), accountId));
        return idempotentExecutor
                .execute(request, BankAccountView.class, () -> service.archive(access, accountId))
                .toResponse(HttpStatus.OK);
    }

    private static UUID parse(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw BankAccountService.notFound();
        }
    }
}

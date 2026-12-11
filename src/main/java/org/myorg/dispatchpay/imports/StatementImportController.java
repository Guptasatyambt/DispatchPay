package org.myorg.dispatchpay.imports;

import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.imports.ImportService.CreatedImport;
import org.myorg.dispatchpay.imports.ImportService.ImportView;
import org.myorg.dispatchpay.imports.ImportService.StatementImport;
import org.myorg.dispatchpay.payment.BankStatements;
import org.myorg.dispatchpay.payment.BankStatements.ImportResult;
import org.myorg.dispatchpay.platform.idempotency.IdempotentCommandExecutor;
import org.myorg.dispatchpay.platform.idempotency.IdempotentRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * M09.S08: {@code POST /v1/statement-imports} starts an {@link ImportType#BANK_STATEMENT} import into
 * one bank account; upload, validation, commit and the error report then follow the
 * {@code /v1/imports/{id}} steps. Requires {@code IMPORT_MANAGE} and {@code STATEMENT_IMPORT}.
 */
@RestController
public class StatementImportController {

    /** @param sizeBytes exact size of the file that will be uploaded */
    public record CreateStatementImportRequest(@NotNull UUID bankAccountId, @NotBlank String fileName,
            @NotNull Long sizeBytes) {
    }

    /**
     * A statement import and, once committed, how its lines landed: {@code skippedRows} are rows the
     * account already had (same reference and direction), imported by an earlier statement.
     *
     * @param result      {@code null} until committed
     * @param skippedRows {@code null} until committed
     */
    public record StatementImportView(ImportView importJob, UUID bankAccountId, ImportResult result,
            Long skippedRows) {
    }

    record CreatePayload(UUID businessId, UUID bankAccountId, String fileName, long sizeBytes) {
    }

    private final ImportService importService;
    private final BankStatements statements;
    private final IdempotentCommandExecutor idempotentExecutor;

    public StatementImportController(ImportService importService, BankStatements statements,
            IdempotentCommandExecutor idempotentExecutor) {
        this.importService = importService;
        this.statements = statements;
        this.idempotentExecutor = idempotentExecutor;
    }

    /**
     * Starts a statement import into an active bank account and returns a short-lived upload URL
     * ({@code 201}).
     */
    @PostMapping("/v1/statement-imports")
    ResponseEntity<CreatedImport> create(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody CreateStatementImportRequest body,
            BusinessAccess access) {
        String fileName = body.fileName().strip();
        long sizeBytes = body.sizeBytes();
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "statement-imports.create",
                idempotencyKey, new CreatePayload(access.businessId(), body.bankAccountId(), fileName, sizeBytes));
        return idempotentExecutor
                .execute(request, CreatedImport.class, () -> {
                    ImportType.BANK_STATEMENT.requireAccess(access);
                    statements.requireImportable(access, body.bankAccountId());
                    return importService.create(access, ImportType.BANK_STATEMENT, fileName, sizeBytes,
                            body.bankAccountId());
                })
                .toResponse(HttpStatus.CREATED);
    }

    /** The import with, once committed, its credits, debits, credits needing review and skipped rows. */
    @GetMapping("/v1/statement-imports/{id}")
    StatementImportView get(BusinessAccess access, @PathVariable String id) {
        UUID importId;
        try {
            importId = UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw ImportService.notFound();
        }
        StatementImport found = importService.findStatementImport(access, importId);
        ImportView job = found.view();
        if (job.status() != ImportStatus.COMMITTED) {
            return new StatementImportView(job, found.bankAccountId(), null, null);
        }
        ImportResult result = statements.result(access.businessId(), importId);
        long skipped = job.totalRows() - result.credits() - result.debits();
        return new StatementImportView(job, found.bankAccountId(), result, skipped);
    }
}

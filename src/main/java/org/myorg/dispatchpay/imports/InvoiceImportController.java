package org.myorg.dispatchpay.imports;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.myorg.dispatchpay.iam.access.BusinessAccess;
import org.myorg.dispatchpay.imports.ImportService.CreatedImport;
import org.myorg.dispatchpay.platform.idempotency.IdempotentCommandExecutor;
import org.myorg.dispatchpay.platform.idempotency.IdempotentRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * M08.S01: {@code POST /v1/invoice-imports} starts an {@link ImportType#INVOICES} import, exactly like
 * {@code POST /v1/imports} with that type; upload, validation and commit then follow the
 * {@code /v1/imports/{id}} steps.
 */
@RestController
public class InvoiceImportController {

    /** @param sizeBytes exact size of the file that will be uploaded */
    public record CreateInvoiceImportRequest(@NotBlank String fileName, @NotNull Long sizeBytes) {
    }

    private final ImportService importService;
    private final IdempotentCommandExecutor idempotentExecutor;

    public InvoiceImportController(ImportService importService, IdempotentCommandExecutor idempotentExecutor) {
        this.importService = importService;
        this.idempotentExecutor = idempotentExecutor;
    }

    /** Starts an invoice import and returns a short-lived upload URL; requires {@code IMPORT_MANAGE}. Returns {@code 201}. */
    @PostMapping("/v1/invoice-imports")
    ResponseEntity<CreatedImport> create(
            @RequestHeader(name = IdempotentCommandExecutor.HEADER, required = false) String idempotencyKey,
            @Valid @RequestBody CreateInvoiceImportRequest body,
            BusinessAccess access) {
        String fileName = body.fileName().strip();
        long sizeBytes = body.sizeBytes();
        IdempotentRequest request = new IdempotentRequest("user:" + access.userId(), "imports.create",
                idempotencyKey, new ImportController.CreatePayload(access.businessId(), ImportType.INVOICES, fileName,
                        sizeBytes));
        return idempotentExecutor
                .execute(request, CreatedImport.class,
                        () -> importService.create(access, ImportType.INVOICES, fileName, sizeBytes))
                .toResponse(HttpStatus.CREATED);
    }
}

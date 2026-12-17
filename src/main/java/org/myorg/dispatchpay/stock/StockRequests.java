package org.myorg.dispatchpay.stock;

import org.myorg.dispatchpay.stock.StockController.InwardRequest;
import org.myorg.dispatchpay.stock.StockService.InwardCommand;

/** Parses stock request bodies exactly as {@link StockController} does, for offline sync commands. */
public final class StockRequests {

    private StockRequests() {
    }

    public static InwardCommand toInwardCommand(InwardRequest body) {
        return StockController.toInwardCommand(body);
    }
}

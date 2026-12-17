package org.myorg.dispatchpay.dispatch;

import org.myorg.dispatchpay.dispatch.DispatchController.CreateDispatchRequest;
import org.myorg.dispatchpay.dispatch.DispatchService.NewDispatch;
import org.myorg.dispatchpay.dispatch.ReturnController.InspectRequest;
import org.myorg.dispatchpay.dispatch.ReturnController.RecordReturnRequest;
import org.myorg.dispatchpay.dispatch.ReturnService.InspectCommand;
import org.myorg.dispatchpay.dispatch.ReturnService.NewReturn;

/** Parses dispatch and return request bodies exactly as their controllers do, for offline sync commands. */
public final class DispatchRequests {

    private DispatchRequests() {
    }

    public static NewDispatch toNewDispatch(CreateDispatchRequest body) {
        return DispatchController.toNewDispatch(body);
    }

    public static NewReturn toNewReturn(RecordReturnRequest body) {
        return ReturnController.toNewReturn(body);
    }

    public static InspectCommand toInspectCommand(InspectRequest body) {
        return ReturnController.toInspectCommand(body);
    }
}

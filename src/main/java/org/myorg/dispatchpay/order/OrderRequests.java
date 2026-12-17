package org.myorg.dispatchpay.order;

import org.myorg.dispatchpay.order.OrderController.CreateOrderRequest;
import org.myorg.dispatchpay.order.OrderController.OrderUpdate;
import org.myorg.dispatchpay.order.OrderService.NewOrder;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/** Parses order request bodies exactly as {@link OrderController} does, for offline sync commands. */
@Component
public class OrderRequests {

    private final OrderController controller;

    OrderRequests(OrderController controller) {
        this.controller = controller;
    }

    public NewOrder toNewOrder(CreateOrderRequest body) {
        return OrderController.toNewOrder(body);
    }

    /** A PATCH body including its {@code version}. */
    public OrderUpdate toOrderUpdate(JsonNode body) {
        return controller.toOrderUpdate(body);
    }
}

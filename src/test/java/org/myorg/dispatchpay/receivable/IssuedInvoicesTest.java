package org.myorg.dispatchpay.receivable;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class IssuedInvoicesTest {

    @Test
    void theNumberPrefixIsTheFirstTwoLettersOfTheBusinessName() {
        assertThat(IssuedInvoices.prefix("Anoop Traders")).isEqualTo("AN");
        assertThat(IssuedInvoices.prefix("anoop traders")).isEqualTo("AN");
        assertThat(IssuedInvoices.prefix("A1 Traders")).isEqualTo("AT");
        assertThat(IssuedInvoices.prefix("1Mart")).isEqualTo("MA");
        assertThat(IssuedInvoices.prefix("Q")).isEqualTo("QX");
        assertThat(IssuedInvoices.prefix("123")).isEqualTo("XX");
    }
}

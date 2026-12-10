package org.myorg.dispatchpay.payment;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** No malware scanner yet: every file that passed the type and size checks is kept, as scanned by "none". */
class PassThroughProofScanner implements ProofScanner {

    static final String NAME = "none";

    @Override
    public Verdict scan(byte[] content, String contentType) {
        return new Verdict(true, NAME, null);
    }

    @Configuration(proxyBeanMethods = false)
    static class Registration {

        @Bean
        @ConditionalOnMissingBean(ProofScanner.class)
        ProofScanner passThroughProofScanner() {
            return new PassThroughProofScanner();
        }
    }
}

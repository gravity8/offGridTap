package com.offgridtap.mockpartner;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * A stand-in bank / wallet for development: customer accounts, customer tokens, and holds that
 * can be placed, checked, captured and released over HTTP. State is in memory.
 *
 * <p>Not a model of any real partner API. The platform talks to it only through its
 * {@code HoldAdapter}, which is where a real partner integration plugs in.
 */
@SpringBootApplication
public class MockPartnerApplication {
    public static void main(String[] args) {
        SpringApplication.run(MockPartnerApplication.class, args);
    }
}

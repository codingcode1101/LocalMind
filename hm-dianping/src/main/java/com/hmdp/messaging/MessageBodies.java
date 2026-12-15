package com.hmdp.messaging;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import org.springframework.stereotype.Component;

@Component
public class MessageBodies {
    private final ObjectMapper json;

    public MessageBodies(ObjectMapper json) {
        this.json = json;
    }

    public <T> T read(byte[] body, Class<T> type) {
        if (body.length > 2048) {
            throw new InvalidBody();
        }
        try {
            T result = json.readerFor(type).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(body);
            if (result == null) {
                throw new InvalidBody();
            }
            return result;
        } catch (IOException e) {
            throw new InvalidBody();
        }
    }

    public static final class InvalidBody extends RuntimeException {
        InvalidBody() { super("Invalid event JSON"); }
    }
}

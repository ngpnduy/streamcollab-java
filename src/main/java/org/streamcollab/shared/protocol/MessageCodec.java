package org.streamcollab.shared.protocol;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import java.io.IOException;

import org.streamcollab.shared.models.AppMessage;

public class MessageCodec {
    private static final ObjectMapper MAPPER = new ObjectMapper()
        .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
    
        public static byte[] encodeMessage(AppMessage message) {
            if (message == null) {
                throw new IllegalArgumentException("Message cannot be null.");
            }

            try {
                return MAPPER.writeValueAsBytes(message);
            } catch (IOException e) {
                throw new RuntimeException("Error in serializing AppMessage", e);
            }
        }

        public static AppMessage decodeMessage(byte[] data) {
            if (data == null || data.length == 0) {
                throw new IllegalArgumentException("Data is empty, cannot decode into AppMessage.");
            }

            try {
                return MAPPER.readValue(data, AppMessage.class);
            } catch (IOException e) {
                throw new RuntimeException("Error in decoding AppMessage", e);
            }
        }
}

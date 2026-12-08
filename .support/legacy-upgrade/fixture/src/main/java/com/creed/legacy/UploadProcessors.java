package com.creed.legacy;

import org.apache.camel.Exchange;
import org.apache.camel.Message;
import org.apache.camel.Processor;

import javax.activation.DataHandler;
import javax.activation.DataSource;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Scanner;

/**
 * Camel 2 attachments live on {@link Message} itself; Camel 3 moved them to camel-attachments' AttachmentMessage.
 * Both call shapes the upgrade has to rewrite: through a {@code Message} variable, and chained on
 * {@code exchange.getIn()}. {@link MailDraft#addAttachment} has the same name and must be left alone.
 */
public final class UploadProcessors {

    private UploadProcessors() {
    }

    /** Puts the body in as an attachment named "file" (a Message variable). */
    public static class AttachFile implements Processor {
        @Override
        public void process(Exchange exchange) {
            Message message = exchange.getIn();
            DataHandler file = new DataHandler(new TextSource("file.txt", message.getBody(String.class)));
            message.addAttachment("file", file);
            new MailDraft().addAttachment("copy", file);
        }
    }

    /** Reads the attachment back (chained on getIn()). */
    public static class ReadFile implements Processor {
        @Override
        public void process(Exchange exchange) throws Exception {
            DataHandler file = exchange.getIn().getAttachment("file");
            try (Scanner text = new Scanner(file.getInputStream(), "UTF-8")) {
                exchange.getIn().setBody(file.getName() + ":" + text.useDelimiter("\\A").next()
                        + ":" + exchange.getIn().getAttachmentNames().size());
            }
        }
    }

    /** Not Camel: a method of the same name the upgrade must not touch. */
    public static class MailDraft {
        public void addAttachment(String name, DataHandler file) {
        }
    }

    private static final class TextSource implements DataSource {
        private final String name;
        private final String text;

        TextSource(String name, String text) {
            this.name = name;
            this.text = text;
        }

        @Override
        public InputStream getInputStream() {
            return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public OutputStream getOutputStream() {
            throw new UnsupportedOperationException();
        }

        @Override
        public String getContentType() {
            return "text/plain";
        }

        @Override
        public String getName() {
            return name;
        }
    }
}

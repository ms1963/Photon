package io.photon.channels;

import io.photon.engine.ReActAgentEngine;
import jakarta.mail.*;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;

import java.util.Properties;

public class EmailChannel implements Runnable {
    private final String host;
    private final String user;
    private final String pass;
    private final ReActAgentEngine engine;
    private volatile boolean running = false;
    private Thread pollerThread;

    public EmailChannel(ReActAgentEngine engine) {
        this(
                System.getenv().getOrDefault("EMAIL_HOST", ""),
                System.getenv().getOrDefault("EMAIL_USER", ""),
                System.getenv().getOrDefault("EMAIL_PASS", ""),
                engine
        );
    }

    public EmailChannel(String host, String user, String pass, ReActAgentEngine engine) {
        this.host = host != null ? host.trim() : "";
        this.user = user != null ? user.trim() : "";
        this.pass = pass != null ? pass.trim() : "";
        this.engine = engine;
    }

    public boolean isEnabled() {
        return !host.isEmpty() && !user.isEmpty() && !pass.isEmpty();
    }

    public synchronized void startPolling() {
        if (!isEnabled()) {
            System.out.println("Email Channel standby (EMAIL_HOST/USER/PASS not configured).");
            return;
        }
        if (running) return;
        running = true;
        pollerThread = Thread.ofVirtual().name("email-poller").start(this);
        System.out.println("Email Channel active (IMAP Polling initialized).");
    }

    public synchronized void stop() {
        running = false;
        if (pollerThread != null) pollerThread.interrupt();
    }

    public String handleIncomingMessage(String from, String subject, String body) {
        if (body == null || body.isBlank()) return "";
        var result = engine.run("mail-" + from, "Email Subject: " + subject + "\nBody: " + body, step -> {});
        return result.finalAnswer();
    }

    @Override
    public void run() {
        Properties props = new Properties();
        props.put("mail.store.protocol", "imaps");
        props.put("mail.imaps.host", host);
        props.put("mail.imaps.port", "993");

        while (running && !Thread.currentThread().isInterrupted()) {
            Store store = null;
            Folder inbox = null;
            try {
                Session session = Session.getInstance(props);
                store = session.getStore("imaps");
                store.connect(host, user, pass);

                inbox = store.getFolder("INBOX");
                inbox.open(Folder.READ_WRITE);

                Message[] messages = inbox.getMessages();
                for (Message msg : messages) {
                    if (!msg.isSet(Flags.Flag.SEEN)) {
                        String subject = msg.getSubject() != null ? msg.getSubject() : "No Subject";
                        String from = "unknown";
                        Address[] senders = msg.getFrom();
                        if (senders != null && senders.length > 0 && senders[0] instanceof InternetAddress ia) {
                            from = ia.getAddress();
                        }
                        Object content = msg.getContent();
                        String body = content instanceof String s ? s : (content != null ? content.toString() : "");

                        final String replyTo = from;
                        Thread.ofVirtual().start(() -> {
                            String answer = handleIncomingMessage(replyTo, subject, body);
                            sendReply(replyTo, "Re: " + subject, answer);
                        });

                        msg.setFlag(Flags.Flag.SEEN, true);
                    }
                }

                inbox.close(false);
                store.close();
                Thread.sleep(30000);
            } catch (InterruptedException ie) {
                break;
            } catch (Exception e) {
                try { Thread.sleep(10000); } catch (InterruptedException ignored) { break; }
            } finally {
                try { if (inbox != null && inbox.isOpen()) inbox.close(false); } catch (Exception ignored) {}
                try { if (store != null && store.isConnected()) store.close(); } catch (Exception ignored) {}
            }
        }
    }

    public boolean sendReply(String to, String subject, String body) {
        if (!isEnabled()) return false;
        Properties smtpProps = new Properties();
        String smtpHost = host.startsWith("imap.") ? "smtp." + host.substring(5) : host;
        smtpProps.put("mail.smtp.host", smtpHost);
        smtpProps.put("mail.smtp.port", "587");
        smtpProps.put("mail.smtp.auth", "true");
        smtpProps.put("mail.smtp.starttls.enable", "true");
        Session session = Session.getInstance(smtpProps, new Authenticator() {
            protected PasswordAuthentication getPasswordAuthentication() {
                return new PasswordAuthentication(user, pass);
            }
        });
        try {
            Message reply = new MimeMessage(session);
            reply.setFrom(new InternetAddress(user));
            reply.setRecipient(Message.RecipientType.TO, new InternetAddress(to));
            reply.setSubject(subject);
            reply.setText(body);
            Transport.send(reply);
            return true;
        } catch (Exception e) {
            System.err.println("Failed to send email reply: " + e.getMessage());
            return false;
        }
    }
}

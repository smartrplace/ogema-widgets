/**
 * ﻿Copyright 2014-2018 Fraunhofer-Gesellschaft zur Förderung der angewandten Wissenschaften e.V.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.ogema.messages.email;

import java.lang.reflect.Method;
import java.security.AccessController;
import java.security.PrivilegedAction;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import javax.mail.Message;
import javax.mail.MessagingException;
import javax.mail.PasswordAuthentication;
import javax.mail.Session;
import javax.mail.Transport;
import javax.mail.internet.InternetAddress;
import javax.mail.internet.MimeMessage;

import org.apache.felix.scr.annotations.Component;
import org.apache.felix.scr.annotations.Service;
import org.ogema.core.application.Application;
import org.ogema.core.application.ApplicationManager;
import org.ogema.core.logging.OgemaLogger;
import org.ogema.core.resourcemanager.AccessPriority;
import org.ogema.core.resourcemanager.pattern.ResourcePatternAccess;

import de.iwes.widgets.api.messaging.listener.MessageListener;
import de.iwes.widgets.api.messaging.listener.ReceivedMessage;
import de.iwes.widgets.api.widgets.localisation.OgemaLocale;

@Component(specVersion = "1.2")
@Service({ Application.class, MessageListener.class })
public class EMailService implements Application, MessageListener {

	private volatile ResourcePatternAccess patternAccess;
	private volatile OgemaLogger logger;
	/** Server URL -> Authentication Method Type supported 
	 *  0 = first try STARTTLS, then try SSL (also used if no entry is found)
	 *  1 = only STARTTLS
	 *  2 = only SSL
	 */

	private Map<String, Integer> authMethods = new HashMap<>();

	/** Base delays (minutes) for resending a message after a temporary SMTP rejection (4xx reply, e.g.
	 * "450 Mail send limit exceeded"). The actual delay of a retry is base + random(0..base), so gateways
	 * that hit the limit of a shared sender account at the same time do not retry at the same time again.
	 * Can be overwritten by the property org.ogema.messages.email.retryDelaysMinutes (comma separated).
	 */
	private static final long[] RETRY_BASE_DELAYS_MIN = getRetryDelays();
	private volatile ScheduledExecutorService retryExecutor;

	private static long[] getRetryDelays() {
		String prop = System.getProperty("org.ogema.messages.email.retryDelaysMinutes");
		if(prop == null || prop.trim().isEmpty())
			return new long[] {5, 15, 60};
		List<Long> result = new ArrayList<>();
		for(String s: prop.split(",")) {
			try {
				long val = Long.parseLong(s.trim());
				if(val > 0)
					result.add(val);
			} catch(NumberFormatException e) {}
		}
		long[] arr = new long[result.size()];
		for(int i=0; i<arr.length; i++)
			arr[i] = result.get(i);
		return arr;
	}

	@Override
	public void start(ApplicationManager am) {
		this.patternAccess = am.getResourcePatternAccess();
		this.logger = am.getLogger();
		this.retryExecutor = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
			@Override
			public Thread newThread(Runnable r) {
				Thread t = new Thread(r, "EMailService-retry");
				t.setDaemon(true);
				return t;
			}
		});
	}

	private static String getSubject(ReceivedMessage ms) {
		try {
			return ms.getOriginalMessage().title(null);
		} catch(Exception e) {
			return "?";
		}
	}

	/** Find the SMTP reply code in the exception chain, also in {@link MessagingException#getNextException()}.
	 * The code is read via reflection (getReturnCode() of com.sun.mail.smtp exceptions) to avoid a package
	 * import of the implementation; as a fallback a message starting with a 3-digit code is evaluated.
	 * @return SMTP reply code or -1 if none is found
	 */
	static int getSmtpReturnCode(Throwable e) {
		Throwable t = e;
		for(int depth = 0; t != null && depth < 10; depth++) {
			try {
				Method m = t.getClass().getMethod("getReturnCode");
				Object code = m.invoke(t);
				if(code instanceof Integer && ((Integer)code) > 0)
					return (Integer)code;
			} catch(Exception noCode) {}
			String msg = t.getMessage();
			if(msg != null && msg.length() >= 4 && Character.isDigit(msg.charAt(0))
					&& Character.isDigit(msg.charAt(1)) && Character.isDigit(msg.charAt(2))
					&& (msg.charAt(3) == ' ' || msg.charAt(3) == '-')) {
				return Integer.parseInt(msg.substring(0, 3));
			}
			Throwable next = null;
			if(t instanceof MessagingException)
				next = ((MessagingException)t).getNextException();
			if(next == null || next == t)
				next = t.getCause();
			t = next;
		}
		return -1;
	}

	/** Short description of the innermost cause, e.g. the SMTP reply without stack trace*/
	private static String getRootMessage(Throwable e) {
		Throwable t = e;
		for(int depth = 0; depth < 10; depth++) {
			Throwable next = (t instanceof MessagingException) ? ((MessagingException)t).getNextException() : null;
			if(next == null || next == t)
				next = t.getCause();
			if(next == null || next == t)
				break;
			t = next;
		}
		String msg = t.getMessage();
		return t.getClass().getSimpleName()+": "+(msg == null ? "" : msg.replaceAll("\\s+", " ").trim());
	}

	/** Same as {@link #sendMail(ReceivedMessage, EmailSenderPattern, List, Properties, String, boolean, int, List, List)}
	 * without retry handling (all failures are logged as errors).*/
	public boolean sendMail(final ReceivedMessage ms, EmailSenderPattern sender, List<String> recipients,
			Properties properties, String encoding, boolean isTrial) throws RuntimeException {
		return sendMail(ms, sender, recipients, properties, encoding, isTrial, 0, null, null);
	}

	/**
	 * @param attempt 0 for the first try, n for the n-th retry
	 * @param failedRecipients if not null all recipients that could not be sent to are added
	 * @param temporaryFailedRecipients if not null recipients rejected by a temporary SMTP error (4xx) are
	 * 		added here and not logged as error (the caller schedules a retry)
	 * @return true if the message was sent to all recipients
	 */
	public boolean sendMail(final ReceivedMessage ms, EmailSenderPattern sender, List<String> recipients,
			Properties properties, final String encoding, boolean isTrial, int attempt,
			List<String> failedRecipients, List<String> temporaryFailedRecipients) throws RuntimeException {

		if(Boolean.getBoolean("org.ogema.messages.email.testwithoutconnection"))
			return true;
		boolean allMessagesSent = true;

		final String email = sender.email.getValue();
		final String pw = sender.password.getValue();
		final String subject = getSubject(ms);

		Session session = Session.getInstance(properties, new javax.mail.Authenticator() {
			protected PasswordAuthentication getPasswordAuthentication() {
				return new PasswordAuthentication(email, pw);
			}
		});

		// session.setDebug(true);

		// Receiver
		List<EmailReceiverPattern> receivers = patternAccess.getPatterns(EmailReceiverPattern.class,
				AccessPriority.PRIO_LOWEST);

		if (receivers.isEmpty()) {
			logger.warn("No email-receivers activated");
			if(failedRecipients != null)
				failedRecipients.addAll(recipients);
			return false;
		}

		for (String receiver : recipients) {

			try {
				final EmailReceiverPattern rec = getReceiver(receiver, receivers);
				if (rec == null) {
					logger.error("User '" + receiver + "' not found");
					continue;
				}

				final Message message = new MimeMessage(session);

				message.setFrom(new InternetAddress(sender.email.getValue()));
				message.setRecipient(Message.RecipientType.TO, new InternetAddress(rec.emailAddress.getValue()));
				message.setSubject(subject);
				String body;
				String msgRaw = ms.getOriginalMessage().message(null);
				if(msgRaw.startsWith("<!DOCTYPE html")) {
					body = msgRaw;
					message.setContent(body, "text/html");
				} else {
					body = "Notification : " + msgRaw + "\n" + "Sender : "
							+ ms.getAppName() + "\n" + "Time : " + new Date(ms.getTimestamp()).toString();
					message.setText(body);
				}

				message.setSentDate(new Date());

				final String retryInfo = attempt > 0 ? " (retry "+attempt+")" : "";
				AccessController.doPrivileged(new PrivilegedAction<Void>() {

					@Override
					public Void run() {
						try {
							Transport.send(message, email, pw);
						} catch (MessagingException e) {
							throw new RuntimeException(e);
						}
						logger.info("Email '{}' sent from {} to {} via {}{}", subject, ms.getAppName(), rec.emailAddress.getValue(),
								encoding, retryInfo);
						return null;
					}
				});

			} catch (Exception e) {
				allMessagesSent = false;
				if(failedRecipients != null)
					failedRecipients.add(receiver);
				int code = getSmtpReturnCode(e);
				if(temporaryFailedRecipients != null && code >= 400 && code < 500) {
					temporaryFailedRecipients.add(receiver);
					logger.warn("Temporary SMTP rejection while sending email '" + subject + "' from user " + sender.email.getValue()
							+ " to user " + receiver + " via " + encoding + ": " + getRootMessage(e));
				} else if(isTrial)
					logger.info("MessagingExpection caught while sending email '" + subject + "' from user " + sender.email.getValue()
					+ " to user " + receiver + " Error: "+e.getMessage());
				else
					logger.error("MessagingExpection caught while sending email '" + subject + "' from user " + sender.email.getValue()
							+ " to user " + receiver, e);
			}
		}

		return allMessagesSent;
	}

	private final static EmailReceiverPattern getReceiver(String userName, List<EmailReceiverPattern> receivers) {
		for (EmailReceiverPattern pat : receivers) {
			if (pat.userName.getValue().equals(userName))
				return pat;
		}
		return null;
	}

	@Override
	public List<String> getKnownUsers() {
		if (patternAccess == null)
			return Collections.emptyList();
		List<EmailReceiverPattern> receivers = patternAccess.getPatterns(EmailReceiverPattern.class,
				AccessPriority.PRIO_LOWEST);
		List<String> users = new ArrayList<String>();
		for (EmailReceiverPattern pattern : receivers) {
			users.add(pattern.userName.getValue());
		}
		return users;
	}

	@Override
	public void newMessageAvailable(ReceivedMessage message, List<String> recipients) {
		send(message, recipients, 0);
	}

	private void send(ReceivedMessage message, List<String> recipients, int attempt) {
		if (patternAccess == null)
			return;

		// Sender
		List<EmailSenderPattern> senders = patternAccess.getPatterns(EmailSenderPattern.class,
				AccessPriority.PRIO_LOWEST);

		if (senders.isEmpty()) {
			logger.error("No sender configured, could not send email");
			return;
		}
		EmailSenderPattern sender = senders.get(0);
		for (EmailSenderPattern pat : senders) {
			if (pat.active.getValue()) {
				if(Boolean.getBoolean("org.ogema.messages.email.smtp.port.to465")) {
					if(pat.port.getValue() == 587)
						pat.port.setValue(465);
				}
				sender = pat;
				break;
			}
		}

		final String url = sender.serverURL.getValue();
		final int port = sender.port.getValue();

		// This method tries to send the message via tls (default). If this does not work for some reason,
		// it will try sending over SSL (with the same port and same host).

		/** We do not store the authentication method persistently, but search for an accepted
		 * method after each restart of the bundle
		 */
		Integer authMethod = authMethods.get(url);
		boolean allMessagesSent = false;
		List<String> openRecipients = recipients;
		List<String> temporaryFailed = new ArrayList<>();
		if(authMethod == null || authMethod == 0 || authMethod == 1) {
			Properties properties = new Properties();
			properties.put("mail.smtp.starttls.enable", "true");
			properties.put("mail.smtp.starttls.required", "true");
			properties.put("mail.smtp.host", url);
			properties.put("mail.smtp.auth", "true");
			properties.put("mail.smtp.port", port);
			properties.put("mail.smtp.debug", "true");

			List<String> failed = new ArrayList<>();
			allMessagesSent = sendMail(message, sender, recipients, properties, "STARTTLS", authMethod == null,
					attempt, failed, temporaryFailed);
			if(allMessagesSent || (failed.size() == temporaryFailed.size())) {
				// Temporary rejections (4xx) come from the server after a successful connection, so STARTTLS works
				authMethods.put(url, 1);
				openRecipients = Collections.emptyList();
			} else {
				// Only recipients that failed permanently are tried again via SSL
				openRecipients = new ArrayList<>(failed);
				openRecipients.removeAll(temporaryFailed);
				if(authMethod == null || authMethod == 0)
					logger.error("Sending message via STARTTLS failed, trying to send it via SSL now, using the same host and port");
				else
					logger.error("Sending message via STARTTLS failed!!");
			}
		}
		if ((!openRecipients.isEmpty()) && (authMethod == null || authMethod == 0 || authMethod == 2)) {

			Properties properties = new Properties();
			properties.put("mail.smtp.ssl.enable", "true");
			properties.put("mail.smtp.host", url);
			properties.put("mail.smtp.auth", "true");
			properties.put("mail.smtp.port", port);
			properties.put("mail.smtp.debug", "true");

			List<String> failed = new ArrayList<>();
			allMessagesSent = sendMail(message, sender, openRecipients, properties, "SSL", false,
					attempt, failed, temporaryFailed);
			if(allMessagesSent || (failed.size() > 0 && temporaryFailed.containsAll(failed)))
				authMethods.put(url, 2);
			if(!allMessagesSent && !temporaryFailed.containsAll(failed))
				logger.error("Sending message via SSL failed!!");
		}

		if(!temporaryFailed.isEmpty())
			scheduleRetry(message, temporaryFailed, attempt);
	}

	private void scheduleRetry(final ReceivedMessage message, final List<String> recipients, final int attempt) {
		final ScheduledExecutorService exec = retryExecutor;
		final OgemaLogger logger = this.logger;
		if(logger == null)
			return;
		final String subject = getSubject(message);
		if(attempt >= RETRY_BASE_DELAYS_MIN.length || exec == null) {
			logger.error("Email '" + subject + "' could not be sent to " + recipients + " after " + (attempt+1)
					+ " attempt(s) due to temporary SMTP rejections, giving up.");
			return;
		}
		final long baseMs = RETRY_BASE_DELAYS_MIN[attempt] * 60000L;
		// random part: base .. 2*base, so senders rejected at the same time spread out
		final long delayMs = baseMs + ThreadLocalRandom.current().nextLong(baseMs + 1);
		logger.warn("Email '" + subject + "' to " + recipients + " will be resent in " + (delayMs / 1000)
				+ " s (retry " + (attempt+1) + " of " + RETRY_BASE_DELAYS_MIN.length + ")");
		try {
			exec.schedule(new Runnable() {
				@Override
				public void run() {
					try {
						send(message, recipients, attempt+1);
					} catch(Exception e) {
						OgemaLogger log = logger;
						if(log != null)
							log.error("Retry of email '" + subject + "' failed", e);
					}
				}
			}, delayMs, TimeUnit.MILLISECONDS);
		} catch(RejectedExecutionException e) {
			logger.warn("Email '" + subject + "' cannot be resent, email service is stopping");
		}
	}

	@Override
	public void stop(AppStopReason arg0) {
		ScheduledExecutorService exec = retryExecutor;
		retryExecutor = null;
		if(exec != null)
			exec.shutdownNow();
		patternAccess = null;
		logger = null;
	}

	@Override
	public String getId() {
		return "Email-connector";
	}

	@Override
	public String getDescription(OgemaLocale locale) {
		return "Email-connector";
	}

}
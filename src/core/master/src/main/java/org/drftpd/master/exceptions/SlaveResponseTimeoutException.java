package org.drftpd.master.exceptions;

/** The master stopped waiting for a reply; the slave may still complete the command. */
public class SlaveResponseTimeoutException extends java.net.SocketTimeoutException {
    public SlaveResponseTimeoutException(String message) { super(message); }
}

package server;

/**
 * Thrown by the parser when a request is malformed or breaks a limit.
 * Carries the HTTP status code the server should answer with
 * (400 Bad Request, 413 Payload Too Large, 414 URI Too Long, etc.).
 */
public class HttpParseException extends Exception {

    private final int statusCode;

    public HttpParseException(int statusCode, String message) {
        super(message);
        this.statusCode = statusCode;
    }

    public int getStatusCode() {
        return statusCode;
    }
}

package server;

/**
 * Turns a parsed request into a response.
 *
 * Handlers can be wrapped (decorator pattern), e.g. a caching layer:
 *   RequestHandler h = new CachingHandler(new StaticFileHandler(config));
 * The connection code only sees this interface, so features can be added
 * without touching the parser or the file-serving code.
 */
public interface RequestHandler {
    HttpResponse handle(HttpRequest request);
}

package com.dangeo.brotherprint;

/** A network printer reachable over IPP (Internet Printing Protocol). */
public final class Printer {
    public final String name;
    public final String host;
    public final int port;
    public final String path; // e.g. "ipp/print" (no leading slash)

    public Printer(String name, String host, int port, String path) {
        this.name = (name == null || name.isEmpty()) ? host : name;
        this.host = host;
        this.port = port <= 0 ? 631 : port;
        String p = path == null ? "" : path.trim();
        while (p.startsWith("/")) p = p.substring(1);
        this.path = p.isEmpty() ? "ipp/print" : p;
    }

    private String hostForUrl() {
        if (host.indexOf(':') >= 0) { // IPv6 literal
            return "[" + host.replace("%", "%25") + "]";
        }
        return host;
    }

    public String httpUrl() {
        return "http://" + hostForUrl() + ":" + port + "/" + path;
    }

    public String ippUri() {
        return "ipp://" + hostForUrl() + ":" + port + "/" + path;
    }

    public Printer withPath(String newPath) {
        return new Printer(name, host, port, newPath);
    }

    public String key() {
        return host + ":" + port + "/" + path;
    }
}

package android.util;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.Reader;
import java.util.ArrayList;
import java.util.regex.Pattern;

/**
 * JVM stand-in for the framework's streaming JSON reader, whose unit-test android.jar stub returns defaults: it lets
 * JVM tests run the production streaming parsers (CmcApiClient's cloud history download). Same API and semantics as
 * the framework class in its default strict mode: the document must be an object or array, nextString() also reads
 * numbers (as their literal text), calls on the wrong token throw IllegalStateException, malformed input throws an
 * IOException and input ending early an EOFException.
 */
public class JsonReader implements Closeable {
    private static final int EMPTY_DOCUMENT = 0, NONEMPTY_DOCUMENT = 1, EMPTY_ARRAY = 2, NONEMPTY_ARRAY = 3,
        EMPTY_OBJECT = 4, DANGLING_NAME = 5, NONEMPTY_OBJECT = 6;
    private static final Pattern NUMBER = Pattern.compile("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?");

    private final Reader in;
    private final ArrayList<Integer> stack = new ArrayList<>();
    private int pushedBack = -2;
    private JsonToken peeked;
    private String value;

    public JsonReader(Reader in) {
        if (in == null) throw new NullPointerException("in == null");
        this.in = in;
        stack.add(EMPTY_DOCUMENT);
    }

    public void setLenient(boolean lenient) {
        if (lenient) throw new UnsupportedOperationException("only strict mode is emulated");
    }

    public boolean isLenient() { return false; }

    private int read() throws IOException {
        if (pushedBack != -2) { int c = pushedBack; pushedBack = -2; return c; }
        return in.read();
    }

    private int nextNonWhitespace(boolean eofAllowed) throws IOException {
        while (true) {
            int c = read();
            if (c == -1) {
                if (eofAllowed) return -1;
                throw new EOFException("End of input");
            }
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') return c;
        }
    }

    private IOException syntaxError(String message) { return new IOException(message); }

    private int top() { return stack.get(stack.size() - 1); }

    private void setTop(int scope) { stack.set(stack.size() - 1, scope); }

    public JsonToken peek() throws IOException {
        if (peeked != null) return peeked;
        int c;
        switch (top()) {
            case EMPTY_DOCUMENT:
                setTop(NONEMPTY_DOCUMENT);
                c = nextNonWhitespace(false);
                if (c != '{' && c != '[') throw syntaxError("Expected JSON document to start with '[' or '{'");
                return peeked = readValue(c);
            case NONEMPTY_DOCUMENT:
                c = nextNonWhitespace(true);
                if (c != -1) throw syntaxError("Expected EOF");
                return peeked = JsonToken.END_DOCUMENT;
            case EMPTY_ARRAY:
                setTop(NONEMPTY_ARRAY);
                c = nextNonWhitespace(false);
                if (c == ']') return peeked = JsonToken.END_ARRAY;
                return peeked = readValue(c);
            case NONEMPTY_ARRAY:
                c = nextNonWhitespace(false);
                if (c == ']') return peeked = JsonToken.END_ARRAY;
                if (c != ',') throw syntaxError("Unterminated array");
                return peeked = readValue(nextNonWhitespace(false));
            case EMPTY_OBJECT:
            case NONEMPTY_OBJECT:
                c = nextNonWhitespace(false);
                if (c == '}') return peeked = JsonToken.END_OBJECT;
                if (top() == NONEMPTY_OBJECT) {
                    if (c != ',') throw syntaxError("Unterminated object");
                    c = nextNonWhitespace(false);
                }
                if (c != '"') throw syntaxError("Expected name");
                value = readString();
                setTop(DANGLING_NAME);
                return peeked = JsonToken.NAME;
            case DANGLING_NAME:
                c = nextNonWhitespace(false);
                if (c != ':') throw syntaxError("Expected ':'");
                setTop(NONEMPTY_OBJECT);
                return peeked = readValue(nextNonWhitespace(false));
            default:
                throw new IllegalStateException("JsonReader is closed");
        }
    }

    private JsonToken readValue(int c) throws IOException {
        switch (c) {
            case '{': return JsonToken.BEGIN_OBJECT;
            case '[': return JsonToken.BEGIN_ARRAY;
            case '"': value = readString(); return JsonToken.STRING;
            default:
                StringBuilder sb = new StringBuilder();
                sb.append((char) c);
                while (true) {
                    int d = read();
                    if (d == -1 || " \t\n\r,:]}".indexOf(d) >= 0 || d == '[' || d == '{' || d == '"') { pushedBack = d; break; }
                    sb.append((char) d);
                }
                String literal = sb.toString();
                value = literal;
                if (literal.equals("true") || literal.equals("false")) return JsonToken.BOOLEAN;
                if (literal.equals("null")) return JsonToken.NULL;
                if (NUMBER.matcher(literal).matches()) return JsonToken.NUMBER;
                if (pushedBack == -1) throw new EOFException("End of input");
                throw syntaxError("Unexpected value " + literal);
        }
    }

    private String readString() throws IOException {
        StringBuilder sb = new StringBuilder();
        while (true) {
            int c = read();
            if (c == -1) throw new EOFException("Unterminated string");
            if (c == '"') return sb.toString();
            if (c != '\\') { sb.append((char) c); continue; }
            int e = read();
            switch (e) {
                case -1: throw new EOFException("Unterminated escape");
                case 'u':
                    int code = 0;
                    for (int i = 0; i < 4; i++) {
                        int h = read();
                        if (h == -1) throw new EOFException("Unterminated escape");
                        int digit = Character.digit(h, 16);
                        if (digit < 0) throw new NumberFormatException("\\u" + (char) h);
                        code = code * 16 + digit;
                    }
                    sb.append((char) code);
                    break;
                case 'b': sb.append('\b'); break;
                case 'f': sb.append('\f'); break;
                case 'n': sb.append('\n'); break;
                case 'r': sb.append('\r'); break;
                case 't': sb.append('\t'); break;
                case '"': case '\\': case '/': sb.append((char) e); break;
                default: throw syntaxError("Invalid escape sequence");
            }
        }
    }

    private void expect(JsonToken token) throws IOException {
        if (peek() != token) throw new IllegalStateException("Expected " + token + " but was " + peek());
        peeked = null;
    }

    public void beginArray() throws IOException { expect(JsonToken.BEGIN_ARRAY); stack.add(EMPTY_ARRAY); }

    public void endArray() throws IOException { expect(JsonToken.END_ARRAY); stack.remove(stack.size() - 1); }

    public void beginObject() throws IOException { expect(JsonToken.BEGIN_OBJECT); stack.add(EMPTY_OBJECT); }

    public void endObject() throws IOException { expect(JsonToken.END_OBJECT); stack.remove(stack.size() - 1); }

    public boolean hasNext() throws IOException {
        JsonToken t = peek();
        return t != JsonToken.END_OBJECT && t != JsonToken.END_ARRAY && t != JsonToken.END_DOCUMENT;
    }

    public String nextName() throws IOException { expect(JsonToken.NAME); return value; }

    public String nextString() throws IOException {
        JsonToken t = peek();
        if (t != JsonToken.STRING && t != JsonToken.NUMBER) throw new IllegalStateException("Expected a string but was " + t);
        peeked = null;
        return value;
    }

    public boolean nextBoolean() throws IOException { expect(JsonToken.BOOLEAN); return value.equals("true"); }

    public void nextNull() throws IOException { expect(JsonToken.NULL); }

    public double nextDouble() throws IOException { return Double.parseDouble(nextString()); }

    public long nextLong() throws IOException { return Long.parseLong(nextString()); }

    public int nextInt() throws IOException { return Integer.parseInt(nextString()); }

    public void skipValue() throws IOException {
        int depth = 0;
        do {
            switch (peek()) {
                case BEGIN_ARRAY: beginArray(); depth++; break;
                case BEGIN_OBJECT: beginObject(); depth++; break;
                case END_ARRAY: if (depth == 0) throw new IllegalStateException("No value to skip"); endArray(); depth--; break;
                case END_OBJECT: if (depth == 0) throw new IllegalStateException("No value to skip"); endObject(); depth--; break;
                case NAME: nextName(); break;
                case STRING: case NUMBER: nextString(); break;
                case BOOLEAN: nextBoolean(); break;
                case NULL: nextNull(); break;
                default: throw new IllegalStateException("Cannot skip " + peek());
            }
        } while (depth != 0);
    }

    @Override
    public void close() throws IOException {
        peeked = null;
        stack.clear();
        stack.add(-1);
        in.close();
    }
}

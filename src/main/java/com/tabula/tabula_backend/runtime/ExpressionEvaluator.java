package com.tabula.tabula_backend.runtime;

import java.math.BigDecimal;
import java.util.*;

/**
 * Sandboxed JavaScript-style expression evaluator for node variable assignments.
 * Supports arithmetic, string concatenation, comparisons, logical ops, ternary (? :),
 * common string methods (.toUpperCase(), .toLowerCase(), .trim(), .length, .includes(), .replace()),
 * and Math/Number/String helpers without arbitrary code execution.
 */
final class ExpressionEvaluator {
    private static final int MAX_LENGTH = 2000;
    private static final int MAX_DEPTH = 48;
    private static final int MAX_STRING_RESULT = 4096;

    private ExpressionEvaluator() {}

    static Optional<Object> tryEvaluate(String raw, Map<String, Object> context, Map<String, String> entityValues) {
        if (raw == null) return Optional.empty();
        String source = raw.strip();
        if (source.isEmpty() || source.length() > MAX_LENGTH) return Optional.empty();
        // Fast check: plain prose without quotes/operators/parens/methods/booleans/numbers should use interpolation.
        if (!looksLikeExpression(source)) return Optional.empty();
        try {
            List<Token> tokens = tokenize(source);
            if (tokens.isEmpty()) return Optional.empty();
            Parser parser = new Parser(tokens, context, entityValues);
            Object result = parser.parseExpression(0);
            if (!parser.isAtEnd()) return Optional.empty();
            return Optional.ofNullable(normalizeResult(result));
        } catch (EvalAbort ex) {
            return Optional.empty();
        }
    }

    private static boolean looksLikeExpression(String s) {
        if (s.equals("true") || s.equals("false") || s.equals("null")) return true;
        if (s.matches("-?\\d+(\\.\\d+)?")) return true;
        if ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'"))) return true;
        return s.contains("+") || s.contains("-") || s.contains("*") || s.contains("/") || s.contains("%")
                || s.contains("?") || s.contains("==") || s.contains("!=") || s.contains("<") || s.contains(">")
                || s.contains("&&") || s.contains("||") || s.contains("(") || s.contains(".");
    }

    private static Object normalizeResult(Object value) {
        if (value instanceof String s && s.length() > MAX_STRING_RESULT) {
            throw new EvalAbort();
        }
        if (value instanceof Double d) {
            if (!Double.isFinite(d)) throw new EvalAbort();
            if (d == Math.rint(d) && Math.abs(d) <= Long.MAX_VALUE / 2.0) {
                return (long) d.doubleValue();
            }
            return BigDecimal.valueOf(d).stripTrailingZeros().doubleValue();
        }
        return value;
    }

    private static final class EvalAbort extends RuntimeException {}

    private enum TokenType {
        NUMBER, STRING, VAR, ENTITY, IDENT,
        PLUS, MINUS, STAR, SLASH, PERCENT,
        LPAREN, RPAREN, DOT, COMMA, QUESTION, COLON,
        BANG, EQ, NEQ, LT, LTE, GT, GTE, AND, OR
    }

    private record Token(TokenType type, String text) {}

    private static List<Token> tokenize(String s) {
        List<Token> tokens = new ArrayList<>();
        int i = 0, n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) { i++; continue; }
            if (c == '"' || c == '\'') {
                char quote = c;
                i++;
                var sb = new StringBuilder();
                boolean closed = false;
                while (i < n) {
                    char ch = s.charAt(i++);
                    if (ch == '\\' && i < n) {
                        char esc = s.charAt(i++);
                        sb.append(switch (esc) {
                            case 'n' -> '\n';
                            case 't' -> '\t';
                            case 'r' -> '\r';
                            default -> esc;
                        });
                    } else if (ch == quote) {
                        closed = true;
                        break;
                    } else {
                        sb.append(ch);
                    }
                }
                if (!closed) throw new EvalAbort();
                tokens.add(new Token(TokenType.STRING, sb.toString()));
                continue;
            }
            if (Character.isDigit(c)) {
                int start = i;
                while (i < n && Character.isDigit(s.charAt(i))) i++;
                if (i < n && s.charAt(i) == '.' && i + 1 < n && Character.isDigit(s.charAt(i + 1))) {
                    i++;
                    while (i < n && Character.isDigit(s.charAt(i))) i++;
                }
                tokens.add(new Token(TokenType.NUMBER, s.substring(start, i)));
                continue;
            }
            if ((c == '$' || c == '@') && i + 1 < n && isIdentStart(s.charAt(i + 1))) {
                int start = i + 1;
                i++;
                while (i < n && isIdentPart(s.charAt(i))) i++;
                tokens.add(new Token(c == '$' ? TokenType.VAR : TokenType.ENTITY, s.substring(start, i)));
                continue;
            }
            if (isIdentStart(c)) {
                int start = i;
                while (i < n && isIdentPart(s.charAt(i))) i++;
                tokens.add(new Token(TokenType.IDENT, s.substring(start, i)));
                continue;
            }
            if (i + 2 < n && (s.startsWith("===", i) || s.startsWith("!==", i))) {
                tokens.add(new Token(s.charAt(i) == '=' ? TokenType.EQ : TokenType.NEQ, s.substring(i, i + 3)));
                i += 3; continue;
            }
            if (i + 1 < n) {
                String two = s.substring(i, i + 2);
                TokenType tt = switch (two) {
                    case "==" -> TokenType.EQ;
                    case "!=" -> TokenType.NEQ;
                    case "<=" -> TokenType.LTE;
                    case ">=" -> TokenType.GTE;
                    case "&&" -> TokenType.AND;
                    case "||" -> TokenType.OR;
                    default -> null;
                };
                if (tt != null) { tokens.add(new Token(tt, two)); i += 2; continue; }
            }
            TokenType single = switch (c) {
                case '+' -> TokenType.PLUS;
                case '-' -> TokenType.MINUS;
                case '*' -> TokenType.STAR;
                case '/' -> TokenType.SLASH;
                case '%' -> TokenType.PERCENT;
                case '(' -> TokenType.LPAREN;
                case ')' -> TokenType.RPAREN;
                case '.' -> TokenType.DOT;
                case ',' -> TokenType.COMMA;
                case '?' -> TokenType.QUESTION;
                case ':' -> TokenType.COLON;
                case '!' -> TokenType.BANG;
                case '<' -> TokenType.LT;
                case '>' -> TokenType.GT;
                default -> throw new EvalAbort();
            };
            tokens.add(new Token(single, String.valueOf(c)));
            i++;
        }
        return tokens;
    }

    private static boolean isIdentStart(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_';
    }

    private static boolean isIdentPart(char c) {
        return isIdentStart(c) || (c >= '0' && c <= '9');
    }

    private static final class Parser {
        private final List<Token> tokens;
        private final Map<String, Object> context;
        private final Map<String, String> entityValues;
        private int pos = 0;

        Parser(List<Token> tokens, Map<String, Object> context, Map<String, String> entityValues) {
            this.tokens = tokens;
            this.context = context;
            this.entityValues = entityValues;
        }

        boolean isAtEnd() { return pos >= tokens.size(); }
        private Token peek() { return isAtEnd() ? null : tokens.get(pos); }
        private Token advance() { return tokens.get(pos++); }
        private boolean match(TokenType type) {
            if (!isAtEnd() && tokens.get(pos).type() == type) { pos++; return true; }
            return false;
        }
        private void expect(TokenType type) {
            if (!match(type)) throw new EvalAbort();
        }

        Object parseExpression(int depth) {
            if (depth > MAX_DEPTH) throw new EvalAbort();
            return parseTernary(depth + 1);
        }

        private Object parseTernary(int depth) {
            Object cond = parseOr(depth);
            if (match(TokenType.QUESTION)) {
                Object thenVal = parseExpression(depth + 1);
                expect(TokenType.COLON);
                Object elseVal = parseExpression(depth + 1);
                return toBool(cond) ? thenVal : elseVal;
            }
            return cond;
        }

        private Object parseOr(int depth) {
            Object left = parseAnd(depth);
            while (match(TokenType.OR)) {
                Object right = parseAnd(depth);
                left = toBool(left) ? left : right;
            }
            return left;
        }

        private Object parseAnd(int depth) {
            Object left = parseEquality(depth);
            while (match(TokenType.AND)) {
                Object right = parseEquality(depth);
                left = toBool(left) ? right : left;
            }
            return left;
        }

        private Object parseEquality(int depth) {
            Object left = parseComparison(depth);
            while (!isAtEnd() && (peek().type() == TokenType.EQ || peek().type() == TokenType.NEQ)) {
                TokenType op = advance().type();
                Object right = parseComparison(depth);
                boolean eq = looseEquals(left, right);
                left = op == TokenType.EQ ? eq : !eq;
            }
            return left;
        }

        private Object parseComparison(int depth) {
            Object left = parseAdd(depth);
            while (!isAtEnd() && EnumSet.of(TokenType.LT, TokenType.LTE, TokenType.GT, TokenType.GTE).contains(peek().type())) {
                TokenType op = advance().type();
                Object right = parseAdd(depth);
                double a = toNumber(left), b = toNumber(right);
                left = switch (op) {
                    case LT -> a < b;
                    case LTE -> a <= b;
                    case GT -> a > b;
                    case GTE -> a >= b;
                    default -> throw new EvalAbort();
                };
            }
            return left;
        }

        private Object parseAdd(int depth) {
            Object left = parseMul(depth);
            while (!isAtEnd() && (peek().type() == TokenType.PLUS || peek().type() == TokenType.MINUS)) {
                TokenType op = advance().type();
                Object right = parseMul(depth);
                if (op == TokenType.PLUS) {
                    Double a = tryNumber(left), b = tryNumber(right);
                    if (a != null && b != null && !(left instanceof String && right instanceof String)) {
                        left = a + b;
                    } else if (left instanceof Number || right instanceof Number) {
                        if (a != null && b != null) left = a + b;
                        else left = checkedConcat(toStr(left), toStr(right));
                    } else {
                        left = checkedConcat(toStr(left), toStr(right));
                    }
                } else {
                    left = toNumber(left) - toNumber(right);
                }
            }
            return left;
        }

        private Object parseMul(int depth) {
            Object left = parseUnary(depth);
            while (!isAtEnd() && EnumSet.of(TokenType.STAR, TokenType.SLASH, TokenType.PERCENT).contains(peek().type())) {
                TokenType op = advance().type();
                Object right = parseUnary(depth);
                double a = toNumber(left), b = toNumber(right);
                left = switch (op) {
                    case STAR -> a * b;
                    case SLASH -> { if (b == 0.0) throw new EvalAbort(); yield a / b; }
                    case PERCENT -> { if (b == 0.0) throw new EvalAbort(); yield a % b; }
                    default -> throw new EvalAbort();
                };
            }
            return left;
        }

        private Object parseUnary(int depth) {
            if (match(TokenType.BANG)) return !toBool(parseUnary(depth + 1));
            if (match(TokenType.MINUS)) return -toNumber(parseUnary(depth + 1));
            if (match(TokenType.PLUS)) return toNumber(parseUnary(depth + 1));
            return parsePostfix(depth);
        }

        private Object parsePostfix(int depth) {
            Object target = parsePrimary(depth);
            while (match(TokenType.DOT)) {
                if (isAtEnd() || peek().type() != TokenType.IDENT) throw new EvalAbort();
                String member = advance().text();
                if (match(TokenType.LPAREN)) {
                    List<Object> args = parseArgs(depth);
                    target = invokeMember(target, member, args);
                } else {
                    if ("length".equals(member)) {
                        target = (long) toStr(target).length();
                    } else {
                        throw new EvalAbort();
                    }
                }
            }
            return target;
        }

        private Object parsePrimary(int depth) {
            if (isAtEnd()) throw new EvalAbort();
            Token tok = advance();
            return switch (tok.type()) {
                case NUMBER -> Double.parseDouble(tok.text());
                case STRING -> tok.text();
                case VAR -> context.getOrDefault(tok.text(), "");
                case ENTITY -> entityValues.containsKey(tok.text()) ? entityValues.get(tok.text()) : context.getOrDefault(tok.text(), "");
                case LPAREN -> {
                    Object inner = parseExpression(depth + 1);
                    expect(TokenType.RPAREN);
                    yield inner;
                }
                case IDENT -> switch (tok.text()) {
                    case "true" -> Boolean.TRUE;
                    case "false" -> Boolean.FALSE;
                    case "null" -> null;
                    case "Number" -> { expect(TokenType.LPAREN); List<Object> a = parseArgs(depth); yield a.isEmpty() ? 0.0 : toNumber(a.getFirst()); }
                    case "String" -> { expect(TokenType.LPAREN); List<Object> a = parseArgs(depth); yield a.isEmpty() ? "" : toStr(a.getFirst()); }
                    case "Boolean" -> { expect(TokenType.LPAREN); List<Object> a = parseArgs(depth); yield !a.isEmpty() && toBool(a.getFirst()); }
                    case "Math" -> {
                        expect(TokenType.DOT);
                        if (isAtEnd() || peek().type() != TokenType.IDENT) throw new EvalAbort();
                        String fn = advance().text();
                        expect(TokenType.LPAREN);
                        List<Object> a = parseArgs(depth);
                        yield switch (fn) {
                            case "round" -> (double) Math.round(toNumber(a.getFirst()));
                            case "floor" -> Math.floor(toNumber(a.getFirst()));
                            case "ceil" -> Math.ceil(toNumber(a.getFirst()));
                            case "abs" -> Math.abs(toNumber(a.getFirst()));
                            case "min" -> Math.min(toNumber(a.get(0)), toNumber(a.get(1)));
                            case "max" -> Math.max(toNumber(a.get(0)), toNumber(a.get(1)));
                            default -> throw new EvalAbort();
                        };
                    }
                    default -> throw new EvalAbort();
                };
                default -> throw new EvalAbort();
            };
        }

        private List<Object> parseArgs(int depth) {
            List<Object> args = new ArrayList<>();
            if (!match(TokenType.RPAREN)) {
                do {
                    args.add(parseExpression(depth + 1));
                } while (match(TokenType.COMMA));
                expect(TokenType.RPAREN);
            }
            return args;
        }

        private static Object invokeMember(Object target, String member, List<Object> args) {
            String s = toStr(target);
            return switch (member) {
                case "toUpperCase" -> s.toUpperCase(Locale.ROOT);
                case "toLowerCase" -> s.toLowerCase(Locale.ROOT);
                case "trim" -> s.trim();
                case "includes" -> !args.isEmpty() && s.contains(toStr(args.getFirst()));
                case "startsWith" -> !args.isEmpty() && s.startsWith(toStr(args.getFirst()));
                case "endsWith" -> !args.isEmpty() && s.endsWith(toStr(args.getFirst()));
                case "replace" -> {
                    if (args.size() < 2) yield s;
                    String replaced = s.replace(toStr(args.get(0)), toStr(args.get(1)));
                    if (replaced.length() > MAX_STRING_RESULT) throw new EvalAbort();
                    yield replaced;
                }
                case "toFixed" -> {
                    int digits = args.isEmpty() ? 0 : Math.max(0, Math.min(6, (int) toNumber(args.getFirst())));
                    yield String.format(Locale.ROOT, "%." + digits + "f", toNumber(target));
                }
                default -> throw new EvalAbort();
            };
        }

        private static String checkedConcat(String a, String b) {
            if (a.length() + b.length() > MAX_STRING_RESULT) throw new EvalAbort();
            return a + b;
        }

        private static boolean toBool(Object v) {
            if (v == null) return false;
            if (v instanceof Boolean b) return b;
            if (v instanceof Number n) return n.doubleValue() != 0.0;
            return !v.toString().isEmpty();
        }

        private static String toStr(Object v) {
            if (v == null) return "";
            if (v instanceof Double d && d == Math.rint(d) && Math.abs(d) <= Long.MAX_VALUE / 2.0) {
                return Long.toString((long) d.doubleValue());
            }
            return v.toString();
        }

        private static Double tryNumber(Object v) {
            if (v instanceof Number n) return n.doubleValue();
            if (v instanceof String s) {
                String t = s.strip();
                if (t.isEmpty()) return null;
                try { return Double.parseDouble(t); } catch (NumberFormatException ignored) { return null; }
            }
            return null;
        }

        private static double toNumber(Object v) {
            Double n = tryNumber(v);
            if (n == null || !Double.isFinite(n)) throw new EvalAbort();
            return n;
        }

        private static boolean looseEquals(Object a, Object b) {
            if (Objects.equals(a, b)) return true;
            Double na = tryNumber(a), nb = tryNumber(b);
            if (na != null && nb != null) return Double.compare(na, nb) == 0;
            return toStr(a).equals(toStr(b));
        }
    }
}

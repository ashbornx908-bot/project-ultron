package com.projectultron.assistant;

/**
 * Pure Java recursive-descent arithmetic evaluator (zero eval(), safe AST-equivalent).
 * Supports +, -, *, /, ^, parentheses, decimals, and unary minus/plus.
 */
public final class SafeMath {
    private final String s;
    private int pos = -1, ch;

    private SafeMath(String s) { this.s = s; }

    public static double eval(String expr) {
        if (expr == null || expr.trim().isEmpty()) {
            throw new IllegalArgumentException("Empty expression");
        }
        SafeMath p = new SafeMath(expr.trim());
        p.nextChar();
        double x = p.parseExpression();
        if (p.pos < p.s.length()) {
            throw new IllegalArgumentException("Unexpected character: " + (char) p.ch);
        }
        return x;
    }

    private void nextChar() { ch = (++pos < s.length()) ? s.charAt(pos) : -1; }
    private boolean eat(int c) {
        while (ch == ' ') nextChar();
        if (ch == c) { nextChar(); return true; }
        return false;
    }

    private double parseExpression() {
        double x = parseTerm();
        for (;;) {
            if (eat('+')) x += parseTerm();
            else if (eat('-')) x -= parseTerm();
            else return x;
        }
    }

    private double parseTerm() {
        double x = parseFactor();
        for (;;) {
            if (eat('*')) x *= parseFactor();
            else if (eat('/')) x /= parseFactor();
            else return x;
        }
    }

    private double parseFactor() {
        if (eat('+')) return parseFactor();
        if (eat('-')) return -parseFactor();
        double x;
        int startPos = this.pos;
        if (eat('(')) {
            x = parseExpression();
            if (!eat(')')) throw new IllegalArgumentException("Missing closing parenthesis");
        } else if ((ch >= '0' && ch <= '9') || ch == '.') {
            while ((ch >= '0' && ch <= '9') || ch == '.') nextChar();
            x = Double.parseDouble(s.substring(startPos, this.pos));
        } else {
            throw new IllegalArgumentException("Unexpected: " + (char) ch);
        }
        if (eat('^')) {
            double exp = parseFactor();
            if (Math.abs(exp) > 1000) throw new IllegalArgumentException("Exponent too large");
            x = Math.pow(x, exp);
        }
        return x;
    }
}

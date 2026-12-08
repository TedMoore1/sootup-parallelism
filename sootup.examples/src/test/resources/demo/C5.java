public class C5 {
    int g(int x) { return x * 2; }
    int f(int a, int b, int c) {
        int p = g(a) + g(b);
        int q = g(b) + g(c);
        int r = g(c) + g(a);
        return p + q + r;
    }
}

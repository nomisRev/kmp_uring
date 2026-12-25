import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.jar.JarFile;

/**
 * The bytecode size of the methods in a jar that start with one of the prefixes, as class/name.method, the largest
 * first, and exit 1 when one is larger than the limit. HotSpot compiles no method of more than 8,000 bytes
 * (-XX:+DontCompileHugeMethods): it runs interpreted for ever. An inline function counts in each method it is inlined
 * into, as serveHttp does with its handler. And it inlines a method of more than 35 bytes (MaxInlineSize) only where
 * the call is hot.
 *
 *     java scripts/MethodSizes.java LIMIT JAR PREFIX...      e.g. 8000 uring-app-all.jar bench/
 */
public class MethodSizes {
    record Method(String name, int size) {}

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("usage: java MethodSizes.java LIMIT JAR PREFIX...");
            System.exit(2);
        }
        int limit = Integer.parseInt(args[0]);
        List<String> prefixes = List.of(args).subList(2, args.length);
        List<Method> methods = new ArrayList<>();
        try (JarFile jar = new JarFile(args[1])) {
            for (var entry : jar.stream().toList()) {
                String name = entry.getName();
                if (!name.endsWith(".class")) continue;
                String className = name.substring(0, name.length() - ".class".length());
                if (prefixes.stream().noneMatch(p -> className.startsWith(p) || p.startsWith(className + "."))) continue;
                var model = ClassFile.of().parse(jar.getInputStream(entry).readAllBytes());
                String owner = model.thisClass().asInternalName();
                for (var method : model.methods()) {
                    String methodName = owner + "." + method.methodName().stringValue() + method.methodType().stringValue();
                    if (prefixes.stream().noneMatch(methodName::startsWith)) continue;
                    method.findAttribute(Attributes.code()).ifPresent(code -> methods.add(new Method(methodName, code.codeLength())));
                }
            }
        }
        if (methods.isEmpty()) {
            System.err.println("No method in " + args[1] + " starts with " + prefixes);
            System.exit(2);
        }
        methods.sort(Comparator.comparingInt(Method::size).reversed());
        boolean over = false;
        for (int i = 0; i < methods.size(); i++) {
            Method m = methods.get(i);
            boolean tooLarge = m.size() > limit;
            over |= tooLarge;
            if (i < 5 || tooLarge) System.out.printf("%6d %s%s%n", m.size(), m.name(), tooLarge ? "  over " + limit : "");
        }
        System.exit(over ? 1 : 0);
    }
}

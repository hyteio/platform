package io.hyte.platform.mq.jaxb;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

import jakarta.xml.bind.JAXBContext;
import jakarta.xml.bind.annotation.XmlRootElement;

/**
 * Uses JAXB inside the container the way an application bundle does: {@link JAXBContext#newInstance(Class[])}
 * with no provider named, then a marshal and unmarshal. The distribution ITs package it into a bundle that
 * imports only the JAXB API ({@code DistroTestSupport.deployJaxbProbeBundle}). It runs once, when its
 * component is activated, with each context class loader an application thread may have, and writes one line
 * per attempt to {@link #RESULT}.
 */
public class JaxbProbe {

    /** In the container's data directory. */
    public static final String RESULT = "hyte-it-jaxb.txt";
    public static final String OK = "OK ";
    public static final int ATTEMPTS = 3;

    @XmlRootElement
    public static class Item {
        public String name;
    }

    /** The component's activate method. */
    protected void activate() throws IOException {
        List<String> results = new ArrayList<>();
        results.add(attempt("no context class loader", null));
        results.add(attempt("the bundle's class loader", JaxbProbe.class.getClassLoader()));
        results.add(attempt("the system class loader", ClassLoader.getSystemClassLoader()));
        // moved into place, so the test never reads a half-written file
        Path result = Path.of(System.getProperty("karaf.data"), RESULT);
        Path partial = result.resolveSibling(RESULT + ".part");
        Files.write(partial, results);
        Files.move(partial, result, StandardCopyOption.ATOMIC_MOVE);
    }

    private static String attempt(String description, ClassLoader contextClassLoader) {
        Thread thread = Thread.currentThread();
        ClassLoader original = thread.getContextClassLoader();
        thread.setContextClassLoader(contextClassLoader);
        try {
            JAXBContext context = JAXBContext.newInstance(Item.class);
            Item item = new Item();
            item.name = "hyte";
            StringWriter xml = new StringWriter();
            context.createMarshaller().marshal(item, xml);
            Item read = (Item) context.createUnmarshaller().unmarshal(new StringReader(xml.toString()));
            return (item.name.equals(read.name) ? OK : "FAILED (read back " + read.name + ") ") + description
                    + ": " + context.getClass().getName();
        } catch (Exception | LinkageError e) {
            return "FAILED " + description + ": " + e + (e.getCause() == null ? "" : ", caused by " + e.getCause());
        } finally {
            thread.setContextClassLoader(original);
        }
    }
}

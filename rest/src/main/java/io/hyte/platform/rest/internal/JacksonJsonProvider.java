/*
 * Licensed under the Apache License, Version 2.0.
 */
package io.hyte.platform.rest.internal;

import java.util.Dictionary;
import java.util.Hashtable;

import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.hyte.platform.rest.RestConstants;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.MessageBodyWriter;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Constants;
import org.osgi.framework.ServiceRegistration;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.Designate;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

/**
 * Publishes a Jackson JSON provider (jackson-jakarta-rs, java.time support) as a provider service
 * with {@code hyte.rest.provider=jackson}. Applications needing their own ObjectMapper publish
 * their own provider service under another name.
 */
@Component(configurationPid = RestConstants.JACKSON_PROVIDER_PID, service = {}, immediate = true)
@Designate(ocd = JacksonJsonProvider.Config.class)
public class JacksonJsonProvider {

    @ObjectClassDefinition(name = "HYTE REST Jackson JSON provider")
    public @interface Config {

        @AttributeDefinition(description = "Indent JSON output")
        boolean prettyPrint() default false;

        @AttributeDefinition(description = "Write java.time values as numeric timestamps instead of ISO-8601 strings")
        boolean writeDatesAsTimestamps() default false;

        @AttributeDefinition(name = "service.ranking")
        int service_ranking() default 0;
    }

    private ServiceRegistration<?> registration;

    @Activate
    void activate(BundleContext context, Config config) {
        JsonMapper mapper = JsonMapper.builder()
                .addModule(new JavaTimeModule())
                .configure(SerializationFeature.INDENT_OUTPUT, config.prettyPrint())
                .configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, config.writeDatesAsTimestamps())
                .build();
        Object provider = new com.fasterxml.jackson.jakarta.rs.json.JacksonJsonProvider(mapper);
        Dictionary<String, Object> props = new Hashtable<>();
        props.put(RestConstants.PROVIDER, "jackson");
        props.put(Constants.SERVICE_RANKING, config.service_ranking());
        registration = context.registerService(
                new String[] {MessageBodyReader.class.getName(), MessageBodyWriter.class.getName()}, provider, props);
    }

    @Deactivate
    void deactivate() {
        if (registration != null) {
            registration.unregister();
        }
    }
}

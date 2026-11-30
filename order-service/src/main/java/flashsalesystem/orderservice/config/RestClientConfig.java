package flashsalesystem.orderservice.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

// Kept out of OrderServiceApplication so @WebMvcTest slices, which always load the
// main application class, don't try to build these clients without a RestClient.Builder.
@Configuration
public class RestClientConfig
{
    // Each client is built from Spring's auto-configured RestClient.Builder, which carries
    // the observation instrumentation that produces http.client.requests metrics and
    // propagates trace context to downstream services.
    @Bean
    public RestClient inventoryServiceRestClient(RestClient.Builder builder, @Value("${services.inventory-service.url}") String inventoryServiceUrl)
    {
        return builder.baseUrl(inventoryServiceUrl).build();
    }

    @Bean
    public RestClient paymentServiceRestClient(RestClient.Builder builder, @Value("${services.payment-service.url}") String paymentServiceUrl)
    {
        return builder.baseUrl(paymentServiceUrl).build();
    }
}

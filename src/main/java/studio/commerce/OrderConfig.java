package studio.commerce;

import com.xxl.job.core.executor.impl.XxlJobSpringExecutor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableScheduling
class OrderConfig {
    @Bean
    @ConditionalOnExpression("!'${SONORA_XXL_ADMIN:}'.isEmpty()")
    XxlJobSpringExecutor orderJobExecutor(Environment env) {
        var executor = new XxlJobSpringExecutor();
        executor.setAdminAddresses(env.getRequiredProperty("SONORA_XXL_ADMIN"));
        executor.setAppname(env.getProperty("SONORA_XXL_APP","sonora-commerce"));
        executor.setAddress(env.getProperty("SONORA_XXL_ADDRESS",""));
        executor.setPort(env.getProperty("SONORA_XXL_PORT",Integer.class,9999));
        executor.setAccessToken(env.getProperty("SONORA_XXL_TOKEN",""));
        executor.setLogPath(env.getProperty("SONORA_XXL_LOG","./logs/xxl-job"));
        return executor;
    }
}

package dev.spendcontrol;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class SpendControlApplication {

	public static void main(String[] args) {
		SpringApplication.run(SpendControlApplication.class, args);
	}

}

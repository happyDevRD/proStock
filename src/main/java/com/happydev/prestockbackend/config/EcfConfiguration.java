package com.happydev.prestockbackend.config;

import com.happydev.prestockbackend.ecf.EcfProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(EcfProperties.class)
public class EcfConfiguration {
}

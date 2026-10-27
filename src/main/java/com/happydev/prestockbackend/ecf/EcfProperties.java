package com.happydev.prestockbackend.ecf;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Conexión con el proveedor de facturación electrónica (MSeller ECF). El proveedor firma cada
 * comprobante con el certificado .p12 del negocio, lo envía a la DGII y lo guarda 10 años.
 * Las credenciales van en variables de entorno (en el NAS, en el .env del compose).
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "app.ecf")
public class EcfProperties {

    public enum Mode {
        /** No se registra ni se envía nada; los comprobantes E se tratan como antes. */
        OFF,
        /** Se arma y guarda cada comprobante como "simulado", sin llamar al proveedor. */
        SIMULATE,
        /** Envío real al entorno configurado. */
        LIVE
    }

    private Mode mode = Mode.SIMULATE;

    /** TesteCF (pruebas), CerteCF (certificación) o eCF (producción). */
    private String environment = "TesteCF";

    private String baseUrl = "https://ecf.api.mseller.app";

    /** Correo y contraseña de la cuenta del negocio en MSeller (también son las credenciales del API). */
    private String email = "";

    private String password = "";

    /** API Key del entorno configurado (hay una por entorno). */
    private String apiKey = "";

    /**
     * Solo valida el JSON con el proveedor ({@code ?validate=true}) sin firmarlo ni enviarlo a la
     * DGII. Sirve para probar con ventas reales antes de certificarse.
     */
    private boolean validateOnly = false;

    /** Zona horaria de las fechas del comprobante. */
    private String zone = "America/Santo_Domingo";

    public boolean isConfigured() {
        return !email.isBlank() && !password.isBlank() && !apiKey.isBlank();
    }

    public boolean isProduction() {
        return "eCF".equals(environment);
    }
}

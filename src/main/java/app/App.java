package app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

@SpringBootApplication
@RestController
@RequestMapping("/api")
@CrossOrigin(origins = "${FRONT_URL}")
public class App {
    public static void main(String[] args) { SpringApplication.run(App.class, args); }

    private final JdbcClient db;
    private final ObjectMapper json;
    @Value("${CLAVE}") String clave;
    @Value("${CLAVE_CRON:}") String claveCron;
    @Value("${BREVO_API_KEY}") String brevoKey;
    @Value("${BREVO_REMITENTE}") String remitente;
    @Value("${AVISOS_PARA}") String[] destinatarios;

    App(JdbcClient db, ObjectMapper json) {
        this.db = db;
        this.json = json;
        db.sql("CREATE TABLE IF NOT EXISTS aviso_correo (clave TEXT PRIMARY KEY)").update();
    }

    record Estado(long version, JsonNode datos) {}

    private void comprobar(String recibida) {
        comprobar(recibida, clave);
    }

    private void comprobar(String recibida, String esperada) {
        if (recibida == null || esperada.isEmpty() || !MessageDigest.isEqual(recibida.getBytes(), esperada.getBytes()))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }

    private Estado leer() {
        return db.sql("SELECT version, datos::text FROM estado WHERE id = 1").query((rs, n) -> {
            try { return new Estado(rs.getLong(1), json.readTree(rs.getString(2))); }
            catch (Exception e) { throw new IllegalStateException(e); }
        }).single();
    }

    @GetMapping("/datos")
    Estado datos(@RequestHeader(value = "X-Clave", required = false) String k) {
        comprobar(k);
        return leer();
    }

    // Solo guarda si nadie ha cambiado los datos desde que se leyeron
    @PutMapping("/datos")
    Map<String, Long> guardar(@RequestHeader(value = "X-Clave", required = false) String k, @RequestBody Estado e) {
        comprobar(k);
        int filas = db.sql("UPDATE estado SET datos = CAST(? AS jsonb), version = version + 1 WHERE id = 1 AND version = ?")
            .params(e.datos().toString(), e.version()).update();
        if (filas == 0) throw new ResponseStatusException(HttpStatus.CONFLICT);
        return Map.of("version", e.version() + 1);
    }

    // Lo llama un cron externo cada 10 minutos
    @PostMapping("/avisos/cron")
    String avisos(@RequestHeader(value = "X-Clave", required = false) String k) {
        comprobar(k, claveCron); // solo vale la clave del cron, que no da acceso a los datos
        var ahora = ZonedDateTime.now(ZoneId.of("Europe/Madrid"));
        LocalDate hoy = ahora.toLocalDate(), manana = hoy.plusDays(1);
        String hora = String.format("%02d:%02d", ahora.getHour(), ahora.getMinute());
        String claveHoy = hoy.getYear() + "-" + hoy.getMonthValue() + "-" + hoy.getDayOfMonth();
        JsonNode datos = leer().datos();
        var resumen = new ArrayList<String>();
        int enviados = 0;
        for (JsonNode p : datos.path("personas")) {
            String quien = p.path("nombre").asText();
            boolean cajita = false;
            for (JsonNode m : datos.path("meds")) {
                if (!m.path("pid").asText().equals(p.path("id").asText())) continue;
                String nombre = m.path("nombre").asText(), id = m.path("id").asText();
                double toma = 0;
                boolean falta = false;
                for (int i = 0; i < 3; i++) {
                    double d = m.path("dosis").path(i).asDouble();
                    toma += d;
                    if (d > 0 && !datos.path("hechas").has(id + "|" + claveHoy + "|" + i)) falta = true;
                }
                // Avisos a las horas elegidas, hasta que se marque como puesto o dado
                if (falta && activo(m, hoy)) {
                    String ultima = null;
                    for (JsonNode h : m.path("avisos"))
                        if (h.asText().compareTo(hora) <= 0) ultima = h.asText();
                    if (ultima != null && enviarUnaVez(id + "|" + hoy + "|" + ultima,
                            "HOY toca " + nombre + " a " + quien,
                            "Toca " + (m.path("parche").asBoolean() ? "poner el parche " : "dar ") + nombre + " a " + quien
                                + ". Cuando esté hecho, márcalo en Appastillas para que no se repita el aviso.")) enviados++;
                }
                if (toma > 0 && activo(m, manana)) {
                    cajita = true;
                    if (m.path("vispera").asBoolean()) resumen.add("Mañana toca " + nombre + " a " + quien);
                }
                int cada = m.path("cada").asInt();
                double porDia = toma * (cada > 1 ? 1.0 / cada : m.path("dias").size() / 7.0);
                if (porDia > 0 && m.path("pausado").asText("").isEmpty()) {
                    double dias = Math.floor(m.path("quedan").asDouble() / porDia);
                    int duracion = m.path("duracion").asInt();
                    boolean llega = duracion > 0 && dias >= duracion - Math.max(0, desdeInicio(m, hoy));
                    if (dias <= 5 && !llega) resumen.add("Comprar " + nombre + " para " + quien);
                }
            }
            if (cajita && !p.path("opts").path("sinCajita").asBoolean())
                resumen.add("Rellenar la cajita de " + quien + " para mañana");
        }
        if (ahora.getHour() >= 20 && !resumen.isEmpty()
                && enviarUnaVez("resumen|" + hoy, "Appastillas: avisos para mañana", String.join("\n", resumen))) enviados++;
        return "Correos enviados: " + enviados;
    }

    private long desdeInicio(JsonNode m, LocalDate f) {
        String inicio = m.path("inicio").asText(m.path("desde").asText(""));
        return inicio.isEmpty() ? 0 : f.toEpochDay() - LocalDate.parse(inicio).toEpochDay();
    }

    private boolean activo(JsonNode m, LocalDate f) {
        long n = desdeInicio(m, f);
        String pausado = m.path("pausado").asText("");
        if (!pausado.isEmpty() && !f.isBefore(LocalDate.parse(pausado))) return false;
        int duracion = m.path("duracion").asInt(), cada = m.path("cada").asInt();
        if (n < 0 && (m.hasNonNull("inicio") || duracion > 0)) return false;
        if (duracion > 0 && n >= duracion) return false;
        if (cada > 1) return n % cada == 0;
        for (JsonNode d : m.path("dias")) if (d.asInt() == f.getDayOfWeek().getValue() - 1) return true;
        return false;
    }

    private boolean enviarUnaVez(String id, String asunto, String texto) {
        if (db.sql("INSERT INTO aviso_correo VALUES (?) ON CONFLICT DO NOTHING").param(id).update() == 0) return false;
        try {
            for (String email : destinatarios) {
                RestClient.create().post().uri("https://api.brevo.com/v3/smtp/email")
                    .header("api-key", brevoKey)
                    .header("Content-Type", "application/json")
                    .body(Map.of("sender", Map.of("name", "Appastillas", "email", remitente),
                        "to", List.of(Map.of("email", email.trim())),
                        "subject", asunto, "textContent", texto))
                    .retrieve().toBodilessEntity();
            }
        } catch (RuntimeException ex) {
            db.sql("DELETE FROM aviso_correo WHERE clave = ?").param(id).update();
            throw ex;
        }
        return true;
    }
}

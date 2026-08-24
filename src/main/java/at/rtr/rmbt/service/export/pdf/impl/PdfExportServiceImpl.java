package at.rtr.rmbt.service.export.pdf.impl;

import at.rtr.rmbt.constant.Constants;
import at.rtr.rmbt.exception.InvalidRequestParameterException;
import at.rtr.rmbt.repository.OpenTestRepository;
import at.rtr.rmbt.repository.RadioSignalRepository;
import at.rtr.rmbt.response.OpenTestDetailsDTO;
import at.rtr.rmbt.response.SignalValidationRuleDTO;
import at.rtr.rmbt.response.opentest.OpenTestDTO;
import at.rtr.rmbt.response.opentest.OpenTestSearchResponse;
import at.rtr.rmbt.service.FileService;
import at.rtr.rmbt.service.UuidGenerator;
import at.rtr.rmbt.service.export.validator.MobileCertifiedMeasurementValidator;
import at.rtr.rmbt.service.export.pdf.PdfExportService;
import at.rtr.rmbt.service.export.pdf.PdfGenerator;
import at.rtr.rmbt.utils.ConvertUtils;
import at.rtr.rmbt.utils.ExtendedHandlebars;
import at.rtr.rmbt.utils.QueryParser;

import com.google.common.io.Resources;

import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ResourceLoader;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.util.MultiValueMap;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.time.Clock;
import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class PdfExportServiceImpl implements PdfExportService {
    public static final int MAX_RESULTS = 1000; //max results for pdf

    private final OpenTestRepository openTestRepository;
    private final PdfGenerator pdfGenerator;
    private final ResourceLoader resourceLoader;
    private final UuidGenerator uuidGenerator;
    private final Clock clock;
    private final FileService fileService;
    private final RadioSignalRepository radioSignalRepository;

    @Value("${app.fileCache.pdfPath}")
    private String pdfPath;

    @Override
    public ResponseEntity<Object> generatePdf(String acceptHeader, MultiValueMap<String, String> parameters, String lang) {
        final QueryParser qp = new QueryParser();
        //parse the input query
        final List<String> invalidElements = qp.parseQuery(parameters);
        //only accept open_test_uuid and loop_uuid as input parameters
        if (qp.getWhereParams().size() < 1 ||
                (qp.getWhereParams().size() == 1 && (!qp.getWhereParams().containsKey("open_test_uuid") &&
                        !qp.getWhereParams().containsKey("test_uuid") &&
                        !qp.getWhereParams().containsKey("loop_uuid")))) {
            throw new InvalidRequestParameterException("submit open_test_uuid or loop_uuid");
        }


        OpenTestSearchResponse searchResult = openTestRepository.getOpenTestSearchResults(qp, 0, MAX_RESULTS, new HashSet<>());

        //if no measurements - don't generate the application
        if (searchResult.getResults() == null || searchResult.getResults().isEmpty()) {
            return ResponseEntity.notFound()
                .build();
        }

        //date handling
        Date generationDate = new Date(clock.instant().toEpochMilli());
        SimpleDateFormat sdf = new SimpleDateFormat("d.M.yyyy H:mm:ss", Locale.GERMAN);
        sdf.setTimeZone(TimeZone.getTimeZone("Europe/Vienna"));
        SimpleDateFormat filenameDateFormat = new SimpleDateFormat("yyyyMMddHHmmss", Locale.GERMAN);
        filenameDateFormat.setTimeZone(TimeZone.getTimeZone("Europe/Vienna"));
        String filenameDatePart = filenameDateFormat.format(generationDate);

        final Map<String, Object> data = new HashMap<>();
        data.put("date", sdf.format(generationDate));

        //make tests accessible to handlebars
        List<OpenTestDTO> testResults = searchResult.getResults();

        Collections.reverse(testResults);
        data.put("tests", testResults);

        //add all params to the model
        //if not an array, don't make it one
        parameters.keySet().stream().forEach(k -> {
            if (parameters.get(k).size() > 1) {
                String arrayName = k.replace("[]","") + "Arr"; //handlebars does not support square bracket
                data.put(arrayName, parameters.get(k));
            }
            else {
                data.put(k, parameters.getFirst(k));
            }
        });

        final var language = getCurrentLanguage(lang);
        OpenTestDetailsDTO firstTest = null;
        //get details for single results - set more detailled info
        ListIterator<OpenTestDTO> testIterator = testResults.listIterator();
        while (testIterator.hasNext()) {
            OpenTestDTO result = testIterator.next();
            OpenTestDetailsDTO singleTest = openTestRepository.getOpenTestByUuid(ConvertUtils.formatOpenTestUuid(result.getOpenTestUuid()));
            final var signalData = radioSignalRepository.getSignalData(UUID.fromString(ConvertUtils.formatOpenTestUuid(result.getOpenTestUuid())));
            singleTest.setSignalList(signalData);
            singleTest.setTranslatedStatus(translateStatus(singleTest.getStatus(), language));
            testIterator.set(singleTest);
            if(firstTest == null) {
                firstTest = singleTest;
            }
        }

        final var isOpenTestRequest = parameters.containsKey("open_test_uuid");
        final var labels = ResourceBundle.getBundle("SystemMessages", new Locale(language));
        final boolean certifiedMeasurement = Optional.ofNullable(firstTest).map(OpenTestDetailsDTO::getCertMode).orElse(false);
        final boolean mobileMeasurement = Optional.ofNullable(firstTest).map(OpenTestDetailsDTO::isMobileMeasurement).orElse(false);
        final var pdfFilename = !isOpenTestRequest && certifiedMeasurement ? labels.getString("RESULT_PDF_FILENAME_CERTIFIED") : labels.getString("RESULT_PDF_FILENAME");
        final var templateResource = determineTemplate(isOpenTestRequest, certifiedMeasurement, mobileMeasurement);
        final var template = ExtendedHandlebars.getTemplate(templateResource);

        if(certifiedMeasurement) {
            data.put("first", "y");
            data.putIfAbsent("address", firstTest.getCertTestAddress());
        }

        if(certifiedMeasurement && mobileMeasurement) {
            Map<String, Object> validationResult = validateMobileMeasurements(testResults, radioSignalRepository.getSignalValidationRules());
            data.put("valid", validationResult.isEmpty());
            data.putAll(validationResult);
        }

        addLogoPngFile(data);
        addTranslationFiles(language, labels, data);

        try {
            String uuid = uuidGenerator.generateNewUuid().toString();
            Path pdfTarget = pdfGenerator.generatePdf(template, data, uuid);
            return getObjectResponseEntity(acceptHeader, certifiedMeasurement, pdfFilename, filenameDatePart, uuid, pdfTarget);

        } catch (IOException e) {
            log.error("Error", e);
            return ResponseEntity.status(HttpStatus.NOT_IMPLEMENTED).build();
        }
    }

    @Override
    public ResponseEntity<Object> loadPdf(String fileName, String lang) {
        ResourceBundle labels = getLabelsByLang(lang);

        char discriminatorLetter = fileName.charAt(0);
        fileName = fileName.substring(1);

        //keep date, if any
        String[] filenameParts = fileName.split("-");
        String filenameDatePart = "";
        if (filenameParts[filenameParts.length - 1].length() == 14) {
            //subtract from filename date part + "minus"
            fileName = fileName.substring(0, fileName.length() - 15);
            filenameDatePart = "-" + filenameParts[filenameParts.length - 1];
        }

        File retFile = fileService.openFile(pdfPath + File.separator + fileName + ".pdf");

        if (!retFile.exists()) {
            throw new RuntimeException("File not found");
        }

        //different filenames for certified measurement vs loop mode pdf
        String pdfFilename;
        if (discriminatorLetter == 'C') {
            pdfFilename = labels.getString("RESULT_PDF_FILENAME_CERTIFIED");
        } else {
            pdfFilename = labels.getString("RESULT_PDF_FILENAME");
        }

        try {
            byte[] out = Files.readAllBytes(retFile.toPath());
            // RFC 6266 encoding so localized (e.g. Czech) filenames survive the ISO-8859-1 header limit
            ContentDisposition contentDisposition = ContentDisposition.attachment()
                    .filename(pdfFilename + filenameDatePart + ".pdf", StandardCharsets.UTF_8)
                    .build();
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, contentDisposition.toString())
                    .contentType(new MediaType("application", "pdf"))
                    .body(out);

        } catch (IOException e) {
            e.printStackTrace();
            return ResponseEntity.internalServerError()
                    .build();
        }
    }

    private ResourceBundle getLabelsByLang(String lang) {
        String currentLanguage = getCurrentLanguage(lang);
        return ResourceBundle.getBundle("SystemMessages", new Locale(currentLanguage));
    }

    private String getCurrentLanguage(String lang) {
        return Optional.ofNullable(lang)
                .filter(Constants.RMBT_SUPPORTED_LANGUAGES::contains)
                .orElse(Constants.RMBT_DEFAULT_LANGUAGE);
    }

    private void addLogoPngFile(Map<String, Object> data) {
        //add further parameters, i.e. ,logos
        InputStream resourceAsStream = null;
        try {
            resourceAsStream = resourceLoader.getResource("classpath:png/logo.png").getInputStream();
        } catch (IOException e) {
            e.printStackTrace();
        }
        if (resourceAsStream != null) {
            try {
                BufferedImage img2 = ImageIO.read(resourceAsStream);
                ByteArrayOutputStream os = new ByteArrayOutputStream();
                ImageIO.write(img2, "png", os);
                os.flush();
                String imageAsBase64 = org.apache.commons.codec.binary.Base64.encodeBase64String(os.toByteArray());
                data.put("logo", imageAsBase64);
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
    }

    private void addTranslationFiles(String language, ResourceBundle labels, Map<String, Object> data) {
        //add translation files
        if (labels != null) {
            Map<String, String> labelsMap = new HashMap<>();
            Set<String> keys = labels.keySet();
            for (String key : keys) {
                if (key.startsWith("key_")) {
                    labelsMap.put(key.substring(4), labels.getString(key));
                }
            }
            labelsMap.put("lang", language);
            data.put("Lang", labelsMap);
        }
    }

    private ResponseEntity<Object> getObjectResponseEntity(String acceptHeader, boolean certifiedMeasurement, String pdfFilename, String filenameDatePart, String uuid, Path pdfTarget) throws IOException {
        //depending on Accepts-Header, return file or json with link to file
        if (acceptHeader.contains("application/json")) {
            JSONObject retJson = new JSONObject();
            retJson.put("file", (certifiedMeasurement ? "C" : "L") + uuid + "-" + filenameDatePart + ".pdf");

            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(retJson.toString());
        } else {
            // RFC 6266 encoding so localized (e.g. Czech) filenames survive the ISO-8859-1 header limit
            ContentDisposition contentDisposition = ContentDisposition.attachment()
                    .filename(pdfFilename + "-" + filenameDatePart + ".pdf", StandardCharsets.UTF_8)
                    .build();
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, contentDisposition.toString())
                    .contentType(MediaType.APPLICATION_PDF)
                    .body(Files.readAllBytes(pdfTarget));
        }
    }

    private String translateStatus(String status, String lang) {
        if(lang.equals("cs")) {
            if(status == null) {
                return "CHYBA";
            }
            return switch (status) {
                case "FINISHED" -> "DOKONČENO";
                case "ABORTED" -> "PŘERUŠENO";
                default -> "CHYBA";
            };
        }

        return status;
    }

    private Map<String, Object> validateMobileMeasurements(List<OpenTestDTO> testResults, List<SignalValidationRuleDTO> rules) {
        final var validator = new MobileCertifiedMeasurementValidator(testResults, rules);
        validator.validate();
        return validator.getValidationResults();
    }

    @SneakyThrows
    private String determineTemplate(boolean isOpenTest, boolean certifiedMeasurement, boolean isMobile) {
        if(isOpenTest) {
            return Resources.toString(getClass().getClassLoader().getResource("export/export.hbs.html"), StandardCharsets.UTF_8);
        }

        if(certifiedMeasurement && isMobile){
            return Resources.toString(getClass().getClassLoader().getResource("export/export_zert_mobile.hbs.html"), StandardCharsets.UTF_8);
        } else if (certifiedMeasurement && !isMobile) {
            return Resources.toString(getClass().getClassLoader().getResource("export/export_zert.hbs.html"), StandardCharsets.UTF_8);
        } else {
            return Resources.toString(getClass().getClassLoader().getResource("export/export.hbs.html"), StandardCharsets.UTF_8);
        }
    }
}

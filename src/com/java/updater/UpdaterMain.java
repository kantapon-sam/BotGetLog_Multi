package com.java.updater;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFSheet;

public class UpdaterMain {

    private static final DateTimeFormatter LOG_TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String UPDATE_LOG_NAME = "update.log";
    private static final String UPDATE_LOG_RELATIVE_DIR = "_output\\System_Log";
    private static final String USER_INPUT_FILE_NAME = "UserInterface_Input.xlsx";
    private static final Path SITE_REFERENCE = Paths.get("defaults", "NEW_Site.csv");
    private static final String CMDSET_SHEET = "cmdSet";
    private static final Set<String> JUNIPER_CN_NODES = new HashSet<String>(Arrays.asList(
            "HAMMBKBD1KW|10.185.0.11", "HAMMBKBD15W|10.185.0.12",
            "HAMMBKBD26W|10.185.0.13", "HAMMBKBD27W|10.185.0.14",
            "CWTTNTBB2EW|10.185.0.21", "CWTTNTBB24W|10.185.0.22",
            "PTT021OP05M|10.185.0.31", "PTT021OP06M|10.185.0.32"));
    private static final Set<String> PRESERVED_TOP_LEVEL = new HashSet<String>(
            Arrays.asList("UserInterface_Input.xlsx", "DTAC_Database.csv", "_output", "launcher-data"));
    private static final Set<String> APP_MANAGED_TOP_LEVEL = new HashSet<String>(
            Arrays.asList("defaults", "lib", "updater"));
    private static final Set<String> APP_MANAGED_FILES = new HashSet<String>(
            Arrays.asList("BotGetLog_TrueCorp.jar", "BotGetLog_DTAC.jar", "Bot Tool Launcher.jar",
                    "Link_Optical.jar", "ARP.jar", "PTP.jar", "MPLS_LSP.jar",
                    "SID.jar", "Segment_Routing_Prefix.jar", "ISIS_Peer.jar", "Deleted_Log_Checker.jar", "README.TXT"));
    private static final List<String> LEGACY_CLEANUP_PATHS = Arrays.asList(
            "BotGetLog_Multi.jar",
            "analytics.properties",
            "analytics.properties.template",
            "_output\\Analytics");

    public static void main(String[] args) {
        File targetDir = null;
        try {
            Map<String, String> options = parseArgs(args);
            File zipFile = requireFile(options, "--zip");
            targetDir = requireDirectoryPath(options, "--target");
            File launchJar = requireFilePath(options, "--launch");
            String javaCommand = requiredValue(options, "--java");
            String cleanupPath = optionalValue(options, "--cleanup");

            log(targetDir, "Updater started for " + launchJar.getAbsolutePath());
            waitForFileToUnlock(launchJar, 30);
            Path stagingDir = Files.createTempDirectory("botgetlog-update-staging-");
            unzip(zipFile.toPath(), stagingDir);
            // A locked or invalid Input must not leave a new launcher claiming the update succeeded.
            synchronizeUserInputCmdSet(targetDir.toPath(), stagingDir);
            syncTree(stagingDir, targetDir.toPath());
            cleanupLegacyArtifacts(targetDir.toPath());
            Files.deleteIfExists(zipFile.toPath());
            deleteDirectory(stagingDir);
            relaunch(javaCommand, launchJar, targetDir);
            log(targetDir, "Update installed successfully. Launching the new version now.");
            cleanupPath(cleanupPath);
        } catch (Exception e) {
            log(targetDir, "Update failed: " + e.getMessage());
            UpdatePromptDialog.showError("Update Error",
                    "Update failed.\n" + e.getMessage()
                    + "\n\nSee _output\\System_Log\\update.log for details.");
            System.exit(1);
        }
    }

    private static void relaunch(String javaCommand, File launchJar, File targetDir) throws IOException {
        List<String> command = new ArrayList<String>();
        command.add(javaCommand);
        command.add("-jar");
        command.add(launchJar.getAbsolutePath());
        new ProcessBuilder(command)
                .directory(targetDir)
                .start();
    }

    private static void waitForFileToUnlock(File file, int attempts) throws InterruptedException, IOException {
        IOException lastError = null;
        for (int i = 0; i < attempts; i++) {
            try {
                Path probe = file.toPath().resolveSibling(file.getName() + ".lockcheck");
                Files.copy(file.toPath(), probe, StandardCopyOption.REPLACE_EXISTING);
                Files.deleteIfExists(probe);
                return;
            } catch (IOException e) {
                lastError = e;
                Thread.sleep(1000L);
            }
        }
        if (lastError != null) {
            throw lastError;
        }
    }

    private static void unzip(Path zipFile, Path targetDir) throws IOException {
        try (InputStream input = Files.newInputStream(zipFile);
                ZipInputStream zipInput = new ZipInputStream(input)) {
            ZipEntry entry;
            while ((entry = zipInput.getNextEntry()) != null) {
                Path resolved = targetDir.resolve(entry.getName()).normalize();
                if (!resolved.startsWith(targetDir)) {
                    throw new IOException("Blocked zip entry outside target: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(resolved);
                } else {
                    Files.createDirectories(resolved.getParent());
                    Files.copy(zipInput, resolved, StandardCopyOption.REPLACE_EXISTING);
                }
                zipInput.closeEntry();
            }
        }
    }

    private static void syncTree(Path sourceRoot, Path targetRoot) throws IOException {
        Files.walk(targetRoot)
                .sorted(Comparator.reverseOrder())
                .forEach(target -> {
                    try {
                        Path relative = targetRoot.relativize(target);
                        if (relative.toString().isEmpty()) {
                            return;
                        }
                        if (isPreserved(relative) || SITE_REFERENCE.equals(relative)) {
                            return;
                        }
                        if (!isAppManaged(relative)) {
                            return;
                        }
                        Path source = sourceRoot.resolve(relative);
                        if (!Files.exists(source)) {
                            Files.deleteIfExists(target);
                        }
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                });

        Files.walk(sourceRoot).forEach(source -> {
            try {
                Path relative = sourceRoot.relativize(source);
                if (relative.toString().isEmpty()) {
                    return;
                }
                if (isPreserved(relative)) return;
                Path target = targetRoot.resolve(relative);
                if (Files.isDirectory(source)) {
                    Files.createDirectories(target);
                } else if (SITE_REFERENCE.equals(relative)) {
                    // The public package contains only the header. Never replace a local reference.
                    if (Files.notExists(target)) {
                        Files.copy(source, target);
                    }
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
    }

    private static void deleteDirectory(Path dir) throws IOException {
        Files.walk(dir)
                .sorted(Comparator.reverseOrder())
                .forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
        });
    }

    private static void cleanupPath(String cleanupPath) {
        if (cleanupPath == null || cleanupPath.trim().isEmpty()) {
            return;
        }
        try {
            Path path = new File(cleanupPath).toPath();
            if (Files.isDirectory(path)) {
                deleteDirectory(path);
            } else {
                Files.deleteIfExists(path);
            }
        } catch (Exception ignored) {
        }
    }

    private static void cleanupLegacyArtifacts(Path targetRoot) throws IOException {
        for (String relativePath : LEGACY_CLEANUP_PATHS) {
            Path target = targetRoot.resolve(relativePath).normalize();
            if (!target.startsWith(targetRoot) || !Files.exists(target)) {
                continue;
            }

            if (Files.isDirectory(target)) {
                deleteDirectory(target);
            } else {
                Files.deleteIfExists(target);
            }
        }
    }

    private static void synchronizeUserInputCmdSet(Path targetRoot, Path stagingRoot) throws Exception {
        Path userWorkbook = targetRoot.resolve(USER_INPUT_FILE_NAME);
        Path defaultWorkbook = stagingRoot.resolve("defaults").resolve(USER_INPUT_FILE_NAME);
        if (Files.exists(targetRoot.resolve("~$" + USER_INPUT_FILE_NAME))) {
            throw new IOException("Close UserInterface_Input.xlsx in Excel and retry the update.");
        }
        Path tempWorkbook = Files.createTempFile(targetRoot, "cmdset-", ".tmp");
        try {
            Map<String, String> expected;
            if (Files.notExists(userWorkbook)) {
                try (Workbook source = WorkbookFactory.create(defaultWorkbook.toFile(), null, true)) {
                    commandCells(source);
                }
                Files.copy(defaultWorkbook, userWorkbook);
                return;
            }
            String originalHash = AutoUpdateManager.sha256(userWorkbook.toFile());
            try (InputStream input = new BufferedInputStream(Files.newInputStream(userWorkbook));
                    Workbook target = WorkbookFactory.create(input);
                    Workbook source = WorkbookFactory.create(defaultWorkbook.toFile(), null, true)) {
                Sheet sourceSheet = source.getSheet(CMDSET_SHEET);
                expected = commandCells(source);
                int changedTypes = updateJuniperNodeTypes(target, source);
                if (changedTypes == 0 && expected.equals(commandCellsOrEmpty(target))) {
                    log(targetRoot.toFile(), "cmdSet already matches the release.");
                    return;
                }

                int existingIndex = target.getSheetIndex(CMDSET_SHEET);
                if (existingIndex >= 0) {
                    target.removeSheetAt(existingIndex);
                }
                Sheet targetSheet = target.createSheet(CMDSET_SHEET);
                if (existingIndex >= 0 && existingIndex < target.getNumberOfSheets()) {
                    target.setSheetOrder(CMDSET_SHEET, existingIndex);
                }
                copySheetContent(sourceSheet, targetSheet);

                try (FileOutputStream output = new FileOutputStream(tempWorkbook.toFile())) {
                    target.write(output);
                }
            }

            try (InputStream input = new BufferedInputStream(Files.newInputStream(tempWorkbook));
                    Workbook check = WorkbookFactory.create(input)) {
                if (!expected.equals(commandCells(check))) throw new IOException("cmdSet verification failed");
            }
            Path backupDir = targetRoot.resolve("_output").resolve("System_Log").resolve("Input_Backup");
            Files.createDirectories(backupDir);
            Path backup = backupDir.resolve(USER_INPUT_FILE_NAME.replace(
                    ".xlsx", "_before_cmdSet_" + System.currentTimeMillis() + ".xlsx"));
            Files.copy(userWorkbook, backup);
            if (!originalHash.equals(AutoUpdateManager.sha256(backup.toFile()))
                    || !originalHash.equals(AutoUpdateManager.sha256(userWorkbook.toFile()))) {
                throw new IOException("Input changed during update. Retry with the workbook closed.");
            }
            Files.move(tempWorkbook, userWorkbook, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            log(targetRoot.toFile(), "Synchronized cmdSet and matching Juniper CN types in UserInterface_Input.xlsx. Backup: "
                    + backup.getFileName());
        } finally {
            try {
                Files.deleteIfExists(tempWorkbook);
            } catch (IOException ignored) {
            }
        }
    }

    private static Map<String, String> commandCells(Workbook workbook) throws IOException {
        Map<String, String> commands = commandCellsOrEmpty(workbook);
        if (commands.isEmpty()) throw new IOException("Release cmdSet is missing or empty");
        return commands;
    }

    private static Map<String, String> commandCellsOrEmpty(Workbook workbook) {
        Map<String, String> commands = new HashMap<String, String>();
        Sheet sheet = workbook.getSheet(CMDSET_SHEET);
        if (sheet != null) {
            for (Row row : sheet) {
                for (Cell cell : row) {
                    String value = cell.toString();
                    if (!value.trim().isEmpty()) commands.put(cell.getAddress().formatAsString(), value);
                }
            }
        }
        return commands;
    }

    private static int updateJuniperNodeTypes(Workbook target, Workbook source) {
        Sheet defaults = source.getSheet("deviceList_TRUE");
        Sheet installed = target.getSheet("deviceList_TRUE");
        if (defaults == null || installed == null) return 0;
        Set<String> eligible = new HashSet<String>();
        for (Row row : defaults) {
            String identity = cellText(row, 2) + "|" + cellText(row, 3);
            if (JUNIPER_CN_NODES.contains(identity) && "CN".equalsIgnoreCase(cellText(row, 1))
                    && "J-LLDP-Link_OPTIC".equalsIgnoreCase(cellText(row, 4))) {
                eligible.add(identity);
            }
        }
        int changed = 0;
        for (Row row : installed) {
            String identity = cellText(row, 2) + "|" + cellText(row, 3);
            if (eligible.contains(identity) && "MX2020".equalsIgnoreCase(cellText(row, 1))
                    && "J-LLDP-Link_OPTIC".equalsIgnoreCase(cellText(row, 4))) {
                Cell previousType = row.getCell(1);
                CellStyle style = previousType.getCellStyle();
                // Existing inventories use inlineStr cells. Recreate the cell because
                // XSSFCell#setCellValue can leave their old inline text intact.
                row.removeCell(previousType);
                Cell newType = row.createCell(1, CellType.STRING);
                newType.setCellStyle(style);
                newType.setCellValue("CN");
                changed++;
            }
        }
        return changed;
    }

    private static String cellText(Row row, int column) {
        Cell cell = row == null ? null : row.getCell(column);
        return cell == null ? "" : cell.toString().trim();
    }

    private static void copySheetContent(Sheet source, Sheet target) {
        Map<Short, CellStyle> styleCache = new HashMap<Short, CellStyle>();
        target.setDefaultColumnWidth(source.getDefaultColumnWidth());
        target.setDefaultRowHeight(source.getDefaultRowHeight());
        target.setDisplayGridlines(source.isDisplayGridlines());
        target.setPrintGridlines(source.isPrintGridlines());
        target.setFitToPage(source.getFitToPage());
        target.setAutobreaks(source.getAutobreaks());
        copySheetTabColor(source, target);

        int maxColumn = 0;
        for (int rowIndex = 0; rowIndex <= source.getLastRowNum(); rowIndex++) {
            Row sourceRow = source.getRow(rowIndex);
            if (sourceRow == null) {
                continue;
            }
            Row targetRow = target.createRow(rowIndex);
            targetRow.setHeight(sourceRow.getHeight());
            targetRow.setZeroHeight(sourceRow.getZeroHeight());
            if (sourceRow.getRowStyle() != null) {
                targetRow.setRowStyle(copyCellStyle(sourceRow.getRowStyle(), target.getWorkbook(), styleCache));
            }
            int lastCell = sourceRow.getLastCellNum();
            for (int col = 0; col < lastCell; col++) {
                copyCell(sourceRow, targetRow, col, target.getWorkbook(), styleCache);
            }
            maxColumn = Math.max(maxColumn, lastCell);
        }
        for (int col = 0; col < maxColumn; col++) {
            target.setColumnWidth(col, source.getColumnWidth(col));
            target.setColumnHidden(col, source.isColumnHidden(col));
        }
        for (int i = 0; i < source.getNumMergedRegions(); i++) {
            CellRangeAddress region = source.getMergedRegion(i);
            target.addMergedRegion(new CellRangeAddress(region.getFirstRow(), region.getLastRow(),
                    region.getFirstColumn(), region.getLastColumn()));
        }
    }

    private static void copySheetTabColor(Sheet source, Sheet target) {
        if (!(source instanceof XSSFSheet) || !(target instanceof XSSFSheet)) {
            return;
        }
        XSSFColor tabColor = ((XSSFSheet) source).getTabColor();
        if (tabColor != null) {
            ((XSSFSheet) target).setTabColor(tabColor);
        }
    }

    private static void copyCell(Row sourceRow, Row targetRow, int col,
            Workbook targetWorkbook, Map<Short, CellStyle> styleCache) {
        Cell sourceCell = sourceRow.getCell(col);
        if (sourceCell == null) {
            return;
        }
        Cell targetCell = targetRow.createCell(col);
        targetCell.setCellStyle(copyCellStyle(sourceCell.getCellStyle(), targetWorkbook, styleCache));
        CellType type = sourceCell.getCellType();
        switch (type) {
            case STRING:
                targetCell.setCellValue(sourceCell.getStringCellValue());
                break;
            case NUMERIC:
                if (DateUtil.isCellDateFormatted(sourceCell)) {
                    targetCell.setCellValue(sourceCell.getDateCellValue());
                } else {
                    targetCell.setCellValue(sourceCell.getNumericCellValue());
                }
                break;
            case BOOLEAN:
                targetCell.setCellValue(sourceCell.getBooleanCellValue());
                break;
            case FORMULA:
                targetCell.setCellFormula(sourceCell.getCellFormula());
                break;
            case ERROR:
                targetCell.setCellErrorValue(sourceCell.getErrorCellValue());
                break;
            case BLANK:
                break;
            default:
                targetCell.setCellValue(sourceCell.toString());
                break;
        }
    }

    private static CellStyle copyCellStyle(CellStyle sourceStyle, Workbook targetWorkbook,
            Map<Short, CellStyle> styleCache) {
        Short styleIndex = Short.valueOf(sourceStyle.getIndex());
        CellStyle targetStyle = styleCache.get(styleIndex);
        if (targetStyle == null) {
            targetStyle = targetWorkbook.createCellStyle();
            targetStyle.cloneStyleFrom(sourceStyle);
            styleCache.put(styleIndex, targetStyle);
        }
        return targetStyle;
    }

    private static Map<String, String> parseArgs(String[] args) {
        Map<String, String> values = new HashMap<String, String>();
        if (args == null) {
            return values;
        }
        for (int i = 0; i < args.length - 1; i += 2) {
            values.put(args[i], args[i + 1]);
        }
        return values;
    }

    private static String requiredValue(Map<String, String> options, String key) {
        String value = options.get(key);
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("Missing argument " + key);
        }
        return value.trim();
    }

    private static File requireFile(Map<String, String> options, String key) {
        File file = new File(requiredValue(options, key));
        if (!file.isFile()) {
            throw new IllegalArgumentException("File not found for " + key + ": " + file.getAbsolutePath());
        }
        return file;
    }

    private static File requireFilePath(Map<String, String> options, String key) {
        return new File(requiredValue(options, key));
    }

    private static File requireDirectoryPath(Map<String, String> options, String key) {
        File dir = new File(requiredValue(options, key));
        if (!dir.isDirectory()) {
            throw new IllegalArgumentException("Directory not found for " + key + ": " + dir.getAbsolutePath());
        }
        return dir;
    }

    private static String optionalValue(Map<String, String> options, String key) {
        String value = options.get(key);
        return value == null ? "" : value.trim();
    }

    private static boolean isPreserved(Path relative) {
        Path first = relative.getNameCount() > 0 ? relative.getName(0) : relative;
        return first != null && PRESERVED_TOP_LEVEL.contains(first.toString());
    }

    private static boolean isAppManaged(Path relative) {
        Path first = relative.getNameCount() > 0 ? relative.getName(0) : relative;
        if (first == null) {
            return false;
        }

        String name = first.toString();
        return APP_MANAGED_TOP_LEVEL.contains(name) || APP_MANAGED_FILES.contains(name);
    }

    private static void log(File targetDir, String message) {
        if (targetDir == null) {
            return;
        }
        String timestamp = LocalDateTime.now().format(LOG_TIME_FORMAT);
        File logDir = new File(targetDir, UPDATE_LOG_RELATIVE_DIR);
        logDir.mkdirs();
        File logFile = new File(logDir, UPDATE_LOG_NAME);
        try {
            Files.write(logFile.toPath(),
                    Arrays.asList("[" + timestamp + "] " + message),
                    java.nio.charset.StandardCharsets.UTF_8,
                    Files.exists(logFile.toPath())
                            ? new java.nio.file.OpenOption[]{
                                java.nio.file.StandardOpenOption.CREATE,
                                java.nio.file.StandardOpenOption.APPEND
                            }
                            : new java.nio.file.OpenOption[]{
                                java.nio.file.StandardOpenOption.CREATE
                            });
        } catch (IOException ignored) {
        }
    }
}


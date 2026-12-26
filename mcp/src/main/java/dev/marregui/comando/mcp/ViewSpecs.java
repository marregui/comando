package dev.marregui.comando.mcp;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonException;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.view.Clip;
import dev.marregui.comando.core.view.Placement;
import dev.marregui.comando.core.view.ViewSpec;

/**
 * Validates view data from MCP calls into {@link ViewSpec} records. An invalid spec throws
 * {@link IllegalArgumentException} with a message Claude can act on; it never reaches the reducer.
 */
final class ViewSpecs {

    /** The rows one table takes, more are refused: set with the first version, no measurement recorded. */
    static final int MAX_ROWS = 100_000;
    /** The points one plot takes over all its series, more are refused: set as {@link #MAX_ROWS} was. */
    static final int MAX_POINTS = 2_000_000;

    private ViewSpecs() {
    }

    static ViewSpec parse(final String type, final JsonNode data) {
        return switch (type) {
            case "table" -> table(data.path("columns"), data.path("rows"));
            case "plot" -> plot(data);
            case "diff" -> new ViewSpec.Diff(text(data, "path", false), text(data, "before", true),
                    text(data, "after", true));
            case "markdown" -> new ViewSpec.Markdown(text(data, "markdown", true));
            case "text" -> new ViewSpec.Text(path(text(data, "path", false)), text(data, "text", true),
                    text(data, "syntax", false), data.path("line").asInt(0));
            case "tree" -> new ViewSpec.Tree(node(data.path("root"), 0));
            case "deliverables" -> new ViewSpec.Deliverables();
            default -> throw new IllegalArgumentException("unknown view type; use table, plot, diff, markdown, text, "
                    + "tree or deliverables [type=" + type + ']');
        };
    }

    /**
     * Where {@code spec} shows: where {@code args} place it, {@code side} or {@code lower}; with no placement, the
     * files a session wrote in the side pane (record 143) and every other view in the lower panel.
     */
    static Placement placement(final ViewSpec spec, final JsonNode args) {
        final String asked = args.path("placement").asString("");
        if (asked.isEmpty()) {
            return spec instanceof ViewSpec.Deliverables ? Placement.SIDE : Placement.LOWER;
        }
        return "side".equalsIgnoreCase(asked) ? Placement.SIDE : Placement.LOWER;
    }

    static ViewSpec.Table table(final JsonNode columns, final JsonNode rows) {
        if (!columns.isArray() || columns.isEmpty()) {
            throw new IllegalArgumentException("columns must be a non-empty array of names");
        }
        if (!rows.isArray()) {
            throw new IllegalArgumentException("rows must be an array of arrays");
        }
        if (rows.size() > MAX_ROWS) {
            throw new IllegalArgumentException("at most " + MAX_ROWS + " rows; got " + rows.size());
        }
        final List<String> names = new ArrayList<>(columns.size());
        for (final JsonNode c : columns) {
            names.add(c.asString(""));
        }
        final List<List<String>> out = new ArrayList<>(rows.size());
        int i = 0;
        for (final JsonNode r : rows) {
            if (!r.isArray() || r.size() != names.size()) {
                throw new IllegalArgumentException("row " + i + " must be an array of " + names.size() + " values");
            }
            final List<String> row = new ArrayList<>(names.size());
            for (final JsonNode v : r) {
                // JSON null is SQL NULL: a null cell, which the table shows as NULL, not the text "null"
                row.add(v.isNull() ? null : v.isValueNode() ? v.asString("") : v.toString());
            }
            out.add(row);
            i++;
        }
        return new ViewSpec.Table(names, out);
    }

    /**
     * The plot {@code data} asks for: {@code series}, an array of {@code {name, x, y}}; or, for one series, {@code x}
     * and {@code y} beside the title, named after it. An array sent as JSON text ("[1, 2]") reads as the array.
     */
    static ViewSpec.Plot plot(final JsonNode data) {
        JsonNode series = data.path("series");
        if (series.isMissingNode() && data.has("x") && data.has("y")) {
            final ObjectNode one = Json.object().put("name", data.path("title").asString("series 1"));
            one.set("x", data.get("x"));
            one.set("y", data.get("y"));
            series = Json.array().add(one);
        }
        if (!series.isArray() || series.isEmpty()) {
            throw new IllegalArgumentException("series must be a non-empty array of {name, x, y}, or give x and y "
                    + "for one series");
        }
        final List<ViewSpec.Series> out = new ArrayList<>(series.size());
        long points = 0;
        for (final JsonNode s : series) {
            final double[] x = numbers(s.path("x"), "x");
            final double[] y = numbers(s.path("y"), "y");
            points += x.length;
            if (points > MAX_POINTS) {
                throw new IllegalArgumentException("at most " + MAX_POINTS + " points in total");
            }
            out.add(new ViewSpec.Series(s.path("name").asString("series " + (out.size() + 1)), x, y));
        }
        return new ViewSpec.Plot(data.path("x_label").asString(""), data.path("y_label").asString(""),
                data.path("time_x").asBoolean(false), out);
    }

    /** A text view's path: empty, or one the file system can name, so the view can show it. */
    private static String path(final String path) {
        try {
            Path.of(path);
            return path;
        } catch (final InvalidPathException e) {
            throw new IllegalArgumentException("path is not a file path: " + e.getReason());
        }
    }

    private static double[] numbers(final JsonNode given, final String what) {
        JsonNode array = given;
        if (given.isString()) {
            try {
                array = Json.readTree(given.asString(""));
            } catch (final JsonException _) {
                throw new IllegalArgumentException(what + " must be an array of numbers, not text: "
                        + Clip.keepStart(given.asString(""), 40));
            }
        }
        if (!array.isArray()) {
            throw new IllegalArgumentException(what + " must be an array of numbers");
        }
        final double[] out = new double[array.size()];
        int i = 0;
        for (final JsonNode v : array) {
            if (!v.isNumber()) {
                throw new IllegalArgumentException(what + "[" + i + "] is not a number: " + v);
            }
            out[i++] = v.asDouble(0);
        }
        return out;
    }

    private static ViewSpec.TreeNode node(final JsonNode n, final int depth) {
        if (depth > 64) {
            throw new IllegalArgumentException("tree deeper than 64 levels");
        }
        if (!n.isObject()) {
            throw new IllegalArgumentException("a tree node is an object {label, detail, children}");
        }
        final List<ViewSpec.TreeNode> children = new ArrayList<>();
        for (final JsonNode c : n.path("children")) {
            children.add(node(c, depth + 1));
        }
        return new ViewSpec.TreeNode(n.path("label").asString(""), n.path("detail").asString(""), children);
    }

    private static String text(final JsonNode data, final String field, final boolean required) {
        final JsonNode v = data.path(field);
        if (v.isMissingNode() || v.isNull()) {
            if (required) {
                throw new IllegalArgumentException(field + " is required");
            }
            return "";
        }
        return v.asString("");
    }
}

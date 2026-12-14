package mediacenter.ingest;

import java.util.List;
import java.util.Optional;

/**
 * Where a title that has no folder yet should go — the language model's part
 * of filing, behind an interface so the routing can be tested without one.
 */
interface CategoryAdvisor {

    /**
     * @param category   an existing category's label, or the label of a new
     *                   one to create directly under the films or series folder
     * @param confidence how sure the adviser is, from 0 to 1
     */
    record Advice(String category, double confidence) {
    }

    /**
     * @param categories the labels of the existing categories that suit the
     *                   title's kind
     * @return empty when no advice could be had
     */
    Optional<Advice> advise(Identification identification, String fileName, List<String> categories);
}

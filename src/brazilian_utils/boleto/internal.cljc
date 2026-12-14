(ns brazilian-utils.boleto.internal
  "Internal helper functions for boleto validation and processing.
   
   Pure functions for DV calculation, digit parsing, and data extraction."
  (:require [brazilian-utils.helpers :as helpers]))

;; ============================================================================
;; Constants
;; ============================================================================

(def bancario-length 47)
(def arrecadacao-length 48)
(def arrecadacao-block-size 12)
(def arrecadacao-data-size 11)

(def bancario-fields
  "Definition of partial sections for 47-digit boleto validation."
  [{:range [0 9]  :dv-pos 9}      ; Field 1: 9 digits + DV
   {:range [10 20] :dv-pos 20}    ; Field 2: 10 digits + DV  
   {:range [21 31] :dv-pos 31}])  ; Field 3: 10 digits + DV

;; ============================================================================
;; Digit Parsing
;; ============================================================================

(defn parse-digit
  "Converts a character to its numeric value (0-9)."
  [ch]
  (helpers/char->digit ch))

(defn digit-at
  "Gets digit value at position in string, or nil if out of bounds."
  [digits position]
  (when (< position (count digits))
    (parse-digit (nth digits position))))

;; ============================================================================
;; DV Calculation Algorithms
;; ============================================================================

(defn dv-mod10
  "Calcula DV usando Módulo 10 (Luhn alternado 2-1)."
  [digits]
  (let [sum (->> (reverse digits)
                 (map-indexed (fn [idx ch]
                                (let [d (parse-digit ch)
                                      res (* d (if (even? idx) 2 1))]
                                  (if (> res 9) (- res 9) res))))
                 (reduce +))
        rem (mod sum 10)]
    (if (zero? rem) 0 (- 10 rem))))

(defn dv-mod10-arrec
  "Cálculo Módulo 10 para Arrecadação (Luhn 2-1)."
  [digits]
  (let [sum (->> (reverse digits)
                 (map parse-digit)
                 (map * (cycle [2 1]))
                 (map #(if (> % 9) (- % 9) %))
                 (reduce +))
        remainder (mod sum 10)]
    (if (zero? remainder)
      0
      (- 10 remainder))))

(defn dv-mod11-arrec
  "Cálculo Módulo 11 para Arrecadação (Pesos 2-9)."
  [digits]
  (let [sum (->> (reverse digits)
                 (map parse-digit)
                 (map * (cycle [2 3 4 5 6 7 8 9]))
                 (reduce +))
        remainder (mod sum 11)]
    ;; Regra específica Arrecadação:
    ;; Se resto 0 ou 1 -> DV é 0
    ;; Se resto 10 -> DV é 0 (algumas implementações tratam como 0)
    (if (or (= remainder 0) (= remainder 1) (= remainder 10))
      0
      (- 11 remainder))))

(defn dv-mod11-bank
  "Calcula DV usando Módulo 11 para boletos bancários (pesos 2-9)."
  [digits]
  (let [sum (->> digits
                 reverse
                 (map parse-digit)
                 (map * (cycle (range 2 10)))
                 (reduce +))
        remainder (mod sum 11)]
    (if (#{0 1 10} remainder) 1 (- 11 remainder))))

(defn resolve-arrecadacao-dv
  "Define o algoritmo baseado no 3º dígito (Identificador de Valor)."
  [digits]
  (let [id-valor (nth digits 2)]
    (case id-valor
      (\6 \7) dv-mod10-arrec
      (\8 \9) dv-mod11-arrec
      ;; Fallback: Para dígitos 1-5, o padrão de mercado é Mod 10
      dv-mod10-arrec)))

;; ============================================================================
;; Coercion and Conversion
;; ============================================================================

(defn coerce-bancario-digits
  "Pad a 46-digit bank boleto by inserting one zero at position 38 so it matches 47 digits; otherwise return unchanged."
  [digits]
  (cond
    (and (= 46 (count digits)) (<= 38 (count digits)))
    (str (subs digits 0 38) "0" (subs digits 38))

    :else digits))

(defn linha->barcode
  "Converts a digitable line to boleto/barcode format (44 digits)."
  [digits]
  (str (subs digits 0 4) (subs digits 32 47) (subs digits 4 9) (subs digits 10 20) (subs digits 21 31)))

;; ============================================================================
;; Block Validation
;; ============================================================================

(defn arrecadacao-blocks
  "Splits arrecadação digits into blocks of 12."
  [digits]
  (partition arrecadacao-block-size digits))

(defn valid-arrecadacao-block?
  "Validates a single arrecadação block using provided DV function."
  [block dv-fn]
  (let [data (take arrecadacao-data-size block)
        actual-dv (parse-digit (last block))
        expected-dv (dv-fn (apply str data))]
    (= actual-dv expected-dv)))

(defn valid-field?
  "Validates a single bancário field against its DV."
  [{:keys [range dv-pos]} digits]
  (let [[start end] range
        field (subs digits start end)
        calculated-dv (dv-mod10 field)
        actual-dv (digit-at digits dv-pos)]
    (= actual-dv calculated-dv)))

;; ============================================================================
;; Data Extraction
;; ============================================================================

(defn extract-bank-info
  "Extracts bank code and currency from boleto digits.
   
   Args:
     digits - Boleto digit string (minimum 4 digits)
   
   Returns:
     Map with :bank-code (3 digits) and :currency (1 digit)"
  [digits]
  {:bank-code (subs digits 0 3)
   :currency  (subs digits 3 4)})

(defn extract-due-date-factor
  "Extracts due date factor from boleto digits.
   
   The factor represents days since base date (1997-10-07).
   
   Args:
     digits - Boleto digit string (minimum 37 digits)
   
   Returns:
     Integer representing days since base date"
  [digits]
  (helpers/parse-int (subs digits 33 37)))

(defn extract-value
  "Extracts boleto value in cents from boleto digits.
   
   Args:
     digits - Boleto digit string (minimum 47 digits)
   
   Returns:
     Long integer representing value in cents"
  [digits]
  (parse-long (subs digits 37 47)))

(def ^:private factor-cycle-days
  "Due date factors run from 1000 to 9999 and then restart at 1000,
  so each cycle covers 9000 days."
  9000)

(def ^:private first-cycle-start
  "Epoch day of 2000-07-03, the date of factor 1000 in the first cycle
  (counting from the original base date 1997-10-07). The second cycle starts
  on 2025-02-22 (factor 1000 again), as defined by FEBRABAN."
  11141)

(def ^:private legacy-base
  "Epoch day of 1997-10-07, the original base date (factor 0)."
  10141)

(def ^:private days-before-reference
  "How far in the past (in days) a due date may be when resolving the cycle."
  3000)

(def ^:private days-after-reference
  "How far in the future (in days) a due date may be when resolving the cycle."
  5500)

(defn- today-epoch-day []
  #?(:clj  (.toEpochDay (java.time.LocalDate/now))
     :cljs (js/Math.floor (/ (js/Date.now) 86400000))))

(defn- iso->epoch-day [iso-date]
  #?(:clj  (.toEpochDay (java.time.LocalDate/parse iso-date))
     :cljs (let [ms (js/Date.parse iso-date)]
             (when (js/isNaN ms)
               (throw (ex-info "Invalid reference date" {:reference-date iso-date})))
             (js/Math.floor (/ ms 86400000)))))

(defn- epoch-day->iso [epoch-day]
  #?(:clj  (str (java.time.LocalDate/ofEpochDay epoch-day))
     :cljs (.slice (.toISOString (js/Date. (* epoch-day 86400000))) 0 10)))

(defn- resolve-cycle
  "Picks the date for `factor` (>= 1000) whose cycle places it closest to the
  window [reference - 3000 days, reference + 5500 days]."
  [factor reference]
  (let [first-date (+ first-cycle-start (- factor 1000))
        window-start (- reference days-before-reference)
        cycles (max 0 #?(:clj  (long (Math/ceil (/ (- window-start first-date) (double factor-cycle-days))))
                         :cljs (js/Math.ceil (/ (- window-start first-date) factor-cycle-days))))
        candidate (+ first-date (* cycles factor-cycle-days))]
    (if (and (> candidate (+ reference days-after-reference))
             (pos? cycles))
      ;; no cycle falls inside the window: use the closest one
      (let [previous (- candidate factor-cycle-days)]
        (if (< (- reference previous) (- candidate reference)) previous candidate))
      candidate)))

(defn calculate-due-date
  "Calculates the due date from the 4-digit due date factor.

   The factor counts days since 1997-10-07, but since it only has 4 digits
   FEBRABAN restarts it at 1000 on 2025-02-22 (factor 9999 = 2025-02-21,
   factor 1000 = 2025-02-22, 1001 = 2025-02-23, ...). The same factor
   therefore maps to more than one date, one per 9000-day cycle. The cycle is
   chosen so the due date falls between 3000 days before and 5500 days after
   `reference-date` (defaults to today).

   Args:
     due-date-factor - Integer factor from the boleto
     reference-date  - Optional ISO date string (YYYY-MM-DD) used to resolve
                       the cycle (defaults to today)

   Returns:
     ISO date string (YYYY-MM-DD) or nil if factor is 0 or negative
     (factor 0 means the boleto has no due date)

   Examples:
     (calculate-due-date 1000 \"2026-01-01\") ;; => \"2025-02-22\"
     (calculate-due-date 9999 \"2026-01-01\") ;; => \"2025-02-21\"
     (calculate-due-date 1000 \"2001-01-01\") ;; => \"2000-07-03\""
  ([due-date-factor]
   (calculate-due-date due-date-factor nil))
  ([due-date-factor reference-date]
   (when (and due-date-factor (pos? due-date-factor))
     (let [reference (if reference-date
                       (iso->epoch-day reference-date)
                       (today-epoch-day))]
       (epoch-day->iso
        (if (< due-date-factor 1000)
          (+ legacy-base due-date-factor)
          (resolve-cycle due-date-factor reference)))))))

-- Star Schema Benchmark (SSB) PostgreSQL Schema

CREATE TABLE public.customer (
    c_custkey integer NOT NULL,
    c_name character varying(255),
    c_address character varying(255),
    c_city character varying(255),
    c_nation character varying(255),
    c_region character varying(255),
    c_phone character varying(255),
    c_mktsegment character varying(255)
);

CREATE TABLE public.dates (
    d_datekey integer NOT NULL,
    d_date character varying(255),
    d_dayofweek character varying(255),
    d_month character varying(255),
    d_year integer,
    d_yearmonthnum integer,
    d_yearmonth character varying(255),
    d_daynuminweek integer,
    d_daynuminmonth integer,
    d_daynuminyear integer,
    d_monthnuminyear integer,
    d_weeknuminyear integer,
    d_sellingseason character varying(255),
    d_lastdayinweekfl integer,
    d_lastdayinmonthfl integer,
    d_holidayfl integer,
    d_weekdayfl integer
);

CREATE TABLE public.lineorder (
    lo_orderkey integer NOT NULL,
    lo_linenumber integer NOT NULL,
    lo_custkey integer,
    lo_partkey integer,
    lo_suppkey integer,
    lo_orderdate integer,
    lo_orderpriotity character varying(255),
    lo_shippriotity integer,
    lo_quantity integer,
    lo_extendedprice integer,
    lo_ordtotalprice integer,
    lo_discount integer,
    lo_revenue integer,
    lo_supplycost integer,
    lo_tax integer,
    lo_commitdate integer,
    lo_shipmode character varying(255)
);

CREATE TABLE public.part (
    p_partkey integer NOT NULL,
    p_name character varying(255),
    p_mfgr character varying(255),
    p_category character varying(255),
    p_brand character varying(255),
    p_color character varying(255),
    p_type character varying(255),
    p_size integer,
    p_container character varying(255)
);

CREATE TABLE public.supplier (
    s_suppkey integer NOT NULL,
    s_name character varying(255),
    s_address character varying(255),
    s_city character varying(255),
    s_nation character varying(255),
    s_region character varying(255),
    s_phone character varying(255)
);

-- Constraints

ALTER TABLE ONLY public.customer
    ADD CONSTRAINT customer_pkey PRIMARY KEY (c_custkey);

ALTER TABLE ONLY public.dates
    ADD CONSTRAINT dates_pkey PRIMARY KEY (d_datekey);

ALTER TABLE ONLY public.lineorder
    ADD CONSTRAINT lineorder_pkey PRIMARY KEY (lo_orderkey, lo_linenumber);

ALTER TABLE ONLY public.part
    ADD CONSTRAINT part_pkey PRIMARY KEY (p_partkey);

ALTER TABLE ONLY public.supplier
    ADD CONSTRAINT supplier_pkey PRIMARY KEY (s_suppkey);

ALTER TABLE ONLY public.lineorder
    ADD CONSTRAINT lineorder_lo_custkey_fkey FOREIGN KEY (lo_custkey) REFERENCES public.customer(c_custkey);

ALTER TABLE ONLY public.lineorder
    ADD CONSTRAINT lineorder_lo_orderdate_fkey FOREIGN KEY (lo_orderdate) REFERENCES public.dates(d_datekey);

ALTER TABLE ONLY public.lineorder
    ADD CONSTRAINT lineorder_lo_partkey_fkey FOREIGN KEY (lo_partkey) REFERENCES public.part(p_partkey);

ALTER TABLE ONLY public.lineorder
    ADD CONSTRAINT lineorder_lo_suppkey_fkey FOREIGN KEY (lo_suppkey) REFERENCES public.supplier(s_suppkey);
